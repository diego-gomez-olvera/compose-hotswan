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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The delta tier picks its own declarations, and every way it can decline is named.
 *
 * The property under test is not "it finds the right set" but the pair that makes the tier safe to turn
 * on for someone who has never heard of `-PhotswanIosDeltaDecls`:
 *
 *  - it is an over-approximation of the edit (the whole changed file), because the routing gate ⑤ needs
 *    `carried ⊇ modified` and a per-declaration set loses that on the second declaration in a file;
 *  - every path that cannot produce one returns [IosDeltaDeclsDerivation.Unavailable] with a sentence,
 *    never an empty list that reads like "nothing changed".
 */
class IosDeltaDeclsDerivationTest {

  // ── the absent set: what a delta must carry because the running image cannot supply it ──────────────

  private fun manifestWithDecls(
    sources: List<Pair<String, String>>,
    declKeys: List<String>,
  ): String {
    val entries = sources.joinToString(",") { (path, fp) ->
      """{"path":"${path.replace("\\", "\\\\")}","fp":"$fp"}"""
    }
    val decls = declKeys.joinToString(",") { """{"key":"$it","fp":"f","covered":true}""" }
    return """{"schemaVersion":4,"count":0,"build":{"token":"t","module":"<m>","status":"ok",""" +
      """"sources":[$entries]},"composables":[],"reloadableDecls":[$decls]}"""
  }

  @Test
  fun `a declaration the edit added is absent, and one the device already has is not`() {
    // The manifest is the device's baseline: it knows `HomeScreen` and `topInset`, and nothing about
    // `AccentOrange`, so a delta that does not carry it fails to `dlopen`.
    val json = manifestWithDecls(
      sources = listOf("/src/Screen.kt" to fp("stale")),
      declKeys = listOf(
        "org.example.screens.HomeScreen(kotlin.String)",
        "org.example.screens.topInset",
      ),
    )
    val absent = deriveIosDeltaAbsentDecls(json) { screenSource + "\n\nval AccentOrange = 1\n" }
    assertTrue(
      "AccentOrange must be reported absent, got: $absent",
      "org.example.screens.AccentOrange" in absent,
    )
    assertTrue(
      "HomeScreen is on the device and must NOT be carried, got: $absent",
      "org.example.screens.HomeScreen" !in absent,
    )
    assertTrue(
      "topInset is on the device and must NOT be carried, got: $absent",
      "org.example.screens.topInset" !in absent,
    )
  }

  @Test
  fun `a name declared in TWO files is absent, because the baseline cannot say which one it knows`() {
    // `reloadableDecls[].key` is `pkg.Name` with no file, while the promoted symbol is per file. A private
    // name declared in two files must not read as present just because the baseline knows it from the
    // other file, or the delta imports the wrong file's symbol.
    val other = "package demo\n\nprivate val Shared = 1\n"
    val changed = "package demo\n\nprivate val Shared = 2\n"
    val json = manifestWithDecls(
      sources = listOf("/src/Changed.kt" to fp("stale"), "/src/Other.kt" to fp(other)),
      declKeys = listOf("demo.Shared"),
    )
    val absent = deriveIosDeltaAbsentDecls(json) { path ->
      if (path.endsWith("Other.kt")) other else changed
    }
    assertTrue(
      "a name two files declare must be carried, got: $absent",
      "demo.Shared" in absent,
    )
  }

  @Test
  fun `an UNCHANGED file contributes nothing, however much the manifest omits`() {
    // Fingerprint matches, so the file is already described by the manifest. Widening the carry off a file
    // that did not move would make the delta hold copies of values the app is already running.
    val text = screenSource
    val json = manifestWithDecls(
      sources = listOf("/src/Screen.kt" to fp(text)),
      declKeys = listOf("org.example.screens.HomeScreen(kotlin.String)"),
    )
    assertEquals(emptyList<String>(), deriveIosDeltaAbsentDecls(json) { text })
  }

  @Test
  fun `every unknown is fail-closed to empty, which leaves the carry inactive`() {
    assertEquals(emptyList<String>(), deriveIosDeltaAbsentDecls(null) { null })
    // A manifest with no `reloadableDecls` proves nothing about the device; carrying every declaration
    // off it would be the widest possible guess.
    val noDecls = manifest(sources = listOf("/src/Screen.kt" to fp("stale")))
    assertEquals(emptyList<String>(), deriveIosDeltaAbsentDecls(noDecls) { screenSource })
    // ...and so does a degraded stamp.
    val degraded = manifestWithDecls(
      sources = listOf("/src/Screen.kt" to fp("stale")),
      declKeys = listOf("org.example.screens.HomeScreen(kotlin.String)"),
    ).replace("\"status\":\"ok\"", "\"status\":\"degraded\"")
    assertEquals(emptyList<String>(), deriveIosDeltaAbsentDecls(degraded) { screenSource })
  }

  private fun manifest(
    status: String = "ok",
    sources: List<Pair<String, String>>,
  ): String {
    val entries = sources.joinToString(",") { (path, fp) ->
      """{"path":"${path.replace("\\", "\\\\")}","fp":"$fp"}"""
    }
    return """{"schemaVersion":4,"count":0,"build":{"token":"t","module":"<m>","status":"$status",""" +
      """"sources":[$entries]},"composables":[],"reloadableDecls":[]}"""
  }

  private fun fp(text: String): String =
    EmittedClassFingerprint.hash(text.toByteArray(Charsets.UTF_8))

  private val screenSource = """
    package org.example.screens

    import androidx.compose.runtime.Composable

    @Composable
    fun HomeScreen(title: String) {
      Text(title)
    }

    @Composable
    private fun HomeScreenContent(title: String) {
      Text(title)
    }

    @Composable
    fun topInset(): Dp = 12.dp

    class Holder {
      @Composable
      fun NotTopLevel() {
      }
    }
  """.trimIndent()

  private val subjects = listOf(
    "org.example.screens.HomeScreen(kotlin.String)",
    "org.example.screens.HomeScreenContent(kotlin.String)",
    "org.example.screens.topInset()",
    "org.example.screens.NotTopLevel()",
    "org.example.other.Elsewhere()",
  )

  // ── the happy path is a whole file, and that is the design, not an accident ────────────────────────

  @Test
  fun `a changed file yields every reloadable declaration in it, not just the edited one`() {
    // ⑤ compares the edit against what the delta carries, and `modified` is the diff against the last
    // full delivery, so a key stays in it until a full reload promotes the baseline. Editing HomeScreen
    // and then HomeScreenContent with a per-declaration set would carry only the second and be refused.
    val path = "/src/HomeScreen.kt"
    val json = manifest(sources = listOf(path to fp("stale contents")))
    val derived = deriveIosDeltaDecls(json, subjects) { if (it == path) screenSource else null }
    assertEquals(
      IosDeltaDeclsDerivation.Derived(
        listOf(
          "org.example.screens.HomeScreen(kotlin.String)",
          "org.example.screens.HomeScreenContent(kotlin.String)",
          "org.example.screens.topInset()",
        ),
      ),
      derived,
    )
  }

  @Test
  fun `a VALUE composable rides the delta, because its adapter records a baseline`() {
    // `ReloadableAdapterInjector.tryTransformValue` records an `AdaptedBaseline` for value composables,
    // so a declared non-Unit result has a body to carry and must stay in the set.
    val path = "/src/HomeScreen.kt"
    val json = manifest(sources = listOf(path to fp("stale")))
    val derived = deriveIosDeltaDecls(json, subjects) { screenSource }
    val decls = (derived as IosDeltaDeclsDerivation.Derived).decls
    assertTrue(decls.toString(), "org.example.screens.topInset()" in decls)
  }

  // ── what the split still keeps out, and it is what the compiler still refuses ──────────────────────

  @Test
  fun `a type-parameterised declaration is refused, because its T cannot travel to a separate image`() {
    // The compiler refuses a generic composable ("its extracted body mentions the type parameter `T`"),
    // so the head regex must not consume the `<...>` silently and let it into the set, where it would
    // take its whole file down.
    val source = """
      package org.example.screens
      @Composable
      fun <T : Any> HomeScreen(title: String) { }
    """.trimIndent()
    val json = manifest(sources = listOf("/src/Nav.kt" to fp("stale")))
    val derived = deriveIosDeltaDecls(json, subjects) { source }
    val reason = (derived as IosDeltaDeclsDerivation.Unavailable).reason
    assertTrue(reason, reason.contains("org.example.screens.HomeScreen"))
    assertTrue(reason, reason.contains("type parameter"))
  }

  @Test
  fun `the type-parameter refusal costs only itself, not the rest of its file`() {
    // All-or-nothing is the entry's policy, so keeping the one declaration the compiler refuses out of
    // the request is what lets its siblings ship at all.
    val source = """
      package org.example.screens
      @Composable
      fun <T : Any> HomeScreen(title: String) { }
      @Composable
      fun HomeScreenContent(title: String) { }
    """.trimIndent()
    val json = manifest(sources = listOf("/src/Nav.kt" to fp("stale")))
    val decls = (deriveIosDeltaDecls(json, subjects) { source } as IosDeltaDeclsDerivation.Derived).decls
    assertEquals(listOf("org.example.screens.HomeScreenContent(kotlin.String)"), decls)
  }

  @Test
  fun `a VALUE composable past the consultValue band is refused by name`() {
    // `consultValue` is the only reader of an installed value body and its cast table stops at
    // IOS_DELTA_MAX_CONSULT_PARAMS; above it `installNative` still succeeds and the device still acks
    // `delta-installed`, but the compiled baseline is what renders.
    //
    // Unreachable while `tryTransformValue`'s own bound holds (it declines before publishing a subject
    // key), so the fixture builds the key this side cannot otherwise see, the same reason
    // `DeltaInstallEntryInjector.admissionRefusalOf` keeps its own copy of the bound.
    val wide = (1..IOS_DELTA_MAX_CONSULT_PARAMS + 1).joinToString(",") { "kotlin.Int" }
    val json = manifest(sources = listOf("/src/Insets.kt" to fp("stale")))
    val source = "package org.example.screens\n@Composable\nfun topInset(${wide.replace(",", ", ")}): Dp = 1.dp\n"
    val derived = deriveIosDeltaDecls(json, listOf("org.example.screens.topInset($wide)")) { source }
    val reason = (derived as IosDeltaDeclsDerivation.Unavailable).reason
    assertTrue(reason, reason.contains("org.example.screens.topInset"))
    assertTrue(reason, reason.contains("consultValue"))
  }

  @Test
  fun `the same declaration one parameter inside the band is carried`() {
    // The band is the boundary, not a blanket refusal of wide value composables.
    val wide = (1..IOS_DELTA_MAX_CONSULT_PARAMS).joinToString(",") { "kotlin.Int" }
    val json = manifest(sources = listOf("/src/Insets.kt" to fp("stale")))
    val source = "package org.example.screens\n@Composable\nfun topInset(${wide.replace(",", ", ")}): Dp = 1.dp\n"
    val key = "org.example.screens.topInset($wide)"
    assertEquals(
      IosDeltaDeclsDerivation.Derived(listOf(key)),
      deriveIosDeltaDecls(json, listOf(key)) { source },
    )
  }

  @Test
  fun `a subject key's parameters are counted at depth zero`() {
    assertEquals(0, iosDeltaSubjectParamCount("p.Foo()"))
    assertEquals(0, iosDeltaSubjectParamCount("p.<get-X>()"))
    assertEquals(1, iosDeltaSubjectParamCount("p.Foo(kotlin.String)"))
    assertEquals(2, iosDeltaSubjectParamCount("p.Foo(kotlin.String,kotlin.Function1)"))
    // A generic or function type in a parameter position must not inflate the count.
    assertEquals(2, iosDeltaSubjectParamCount("p.Foo(kotlin.collections.Map<A,B>,kotlin.Int)"))
    assertEquals(1, iosDeltaSubjectParamCount("p.Foo((kotlin.Int,kotlin.Int)->kotlin.Unit)"))
    // A key with no parameter list at all is 0 rather than a throw.
    assertEquals(0, iosDeltaSubjectParamCount("p.Foo"))
  }

  @Test
  fun `the band constant agrees with the compiler module's own, which cannot be imported`() {
    // `interpreter-compiler-gradle` and `interpreter-compiler` cannot see each other (the same fence
    // that makes the `-P` codec live twice). A literal on each side is one edit from disagreeing, and a
    // disagreement here ships a delta the device installs and never renders.
    var dir: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
    var root: java.io.File? = null
    while (dir != null && root == null) {
      root = dir.takeIf { java.io.File(it, "settings.gradle.kts").isFile }
      dir = dir.parentFile
    }
    assertTrue("repo root not found", root != null)
    val source = java.io.File(root, "interpreter-compiler").walkTopDown()
      .firstOrNull { it.isFile && it.name == "DeltaInstallEntryInjector.kt" && "/src/main/" in it.path }
    assertTrue("interpreter-compiler/**/DeltaInstallEntryInjector.kt not found", source != null)
    val declared = Regex("""const val MAX_CONSULT_PARAMS: Int = (\d+)""").find(source!!.readText())
    assertTrue("`MAX_CONSULT_PARAMS` must still be declared there — was it renamed?", declared != null)
    assertEquals(
      "the two copies of `HotSwanBlocks.consultValue`'s band must agree",
      declared!!.groupValues[1].toInt(),
      IOS_DELTA_MAX_CONSULT_PARAMS,
    )
  }

  @Test
  fun `a declaration inside a class is not top-level and never travels`() {
    val path = "/src/HomeScreen.kt"
    val json = manifest(sources = listOf(path to fp("stale")))
    val decls = (deriveIosDeltaDecls(json, subjects) { screenSource } as IosDeltaDeclsDerivation.Derived).decls
    assertFalse("org.example.screens.NotTopLevel()" in decls)
  }

  @Test
  fun `an UNCHANGED file contributes nothing even though it declares subjects`() {
    // This is what keeps an untouched dependency module's compile UP-TO-DATE: its own derivation is
    // empty because its own sources match its own stamp.
    val path = "/src/HomeScreen.kt"
    val json = manifest(sources = listOf(path to fp(screenSource)))
    val derived = deriveIosDeltaDecls(json, subjects) { screenSource }
    assertTrue(derived is IosDeltaDeclsDerivation.Unavailable)
    assertTrue(
      (derived as IosDeltaDeclsDerivation.Unavailable).reason,
      derived.reason.contains("no source file changed"),
    )
  }

  // ── every refusal is named, never a silent empty set ────────────────────────────────────────────────

  @Test
  fun `an unreadable source is a refusal, because it may be the file that changed`() {
    // Fail closed. Skipping it would silently derive a set from the other files and ship a delta that
    // does not carry the edit.
    val json = manifest(sources = listOf("/src/A.kt" to fp("x"), "/src/B.kt" to fp("y")))
    val derived = deriveIosDeltaDecls(json, subjects) { if (it == "/src/A.kt") screenSource else null }
    assertTrue(derived is IosDeltaDeclsDerivation.Unavailable)
    assertTrue(
      (derived as IosDeltaDeclsDerivation.Unavailable).reason,
      derived.reason.contains("B.kt") && derived.reason.contains("could not be read"),
    )
  }

  @Test
  fun `no manifest at all is a refusal that says what to do`() {
    val derived = deriveIosDeltaDecls(null, subjects) { screenSource }
    assertTrue(
      (derived as IosDeltaDeclsDerivation.Unavailable).reason,
      derived.reason.contains("no instant-reload data yet"),
    )
  }

  @Test
  fun `a degraded compile's manifest is refused rather than believed`() {
    val json = manifest(status = "degraded:producer-bailed", sources = listOf("/src/A.kt" to fp("x")))
    val derived = deriveIosDeltaDecls(json, subjects) { screenSource }
    assertTrue(
      (derived as IosDeltaDeclsDerivation.Unavailable).reason,
      derived.reason.contains("degraded:producer-bailed"),
    )
  }

  @Test
  fun `a manifest with no build stamp is refused`() {
    val derived = deriveIosDeltaDecls("""{"schemaVersion":4}""", subjects) { screenSource }
    assertTrue(
      (derived as IosDeltaDeclsDerivation.Unavailable).reason,
      derived.reason.contains("no build stamp"),
    )
  }

  @Test
  fun `a stamp recording no sources proves nothing and is refused`() {
    val derived = deriveIosDeltaDecls(manifest(sources = emptyList()), subjects) { screenSource }
    assertTrue(
      (derived as IosDeltaDeclsDerivation.Unavailable).reason,
      derived.reason.contains("records no source files"),
    )
  }

  @Test
  fun `a module that adapts nothing is refused before anything is hashed`() {
    val json = manifest(sources = listOf("/src/A.kt" to fp("x")))
    val derived = deriveIosDeltaDecls(json, emptyList()) { screenSource }
    assertTrue(
      (derived as IosDeltaDeclsDerivation.Unavailable).reason,
      derived.reason.contains("adapts no reloadable declaration"),
    )
  }

  @Test
  fun `a file whose only reloadable declaration cannot ride names the file AND the declaration`() {
    // The one refusal a developer can act on: it names the file, the declaration and the mechanism.
    val typedOnly = """
      package org.example.screens
      @Composable
      fun <T : Any> HomeScreen(title: String) { }
    """.trimIndent()
    val json = manifest(sources = listOf("/src/Nav.kt" to fp("stale")))
    val derived = deriveIosDeltaDecls(json, subjects) { typedOnly }
    val reason = (derived as IosDeltaDeclsDerivation.Unavailable).reason
    assertTrue(reason, reason.contains("Nav.kt"))
    assertTrue(reason, reason.contains("org.example.screens.HomeScreen"))
    assertTrue(reason, reason.contains("type parameter"))
    // ...and it must not say a value composable has nowhere to install: value composables have a
    // baseline, and that sentence would send a developer to remove a return type for no reason.
    assertFalse(reason, reason.contains("return a value"))
  }

  @Test
  fun `a changed file that declares nothing reloadable names the file`() {
    val json = manifest(sources = listOf("/src/Utils.kt" to fp("stale")))
    val derived = deriveIosDeltaDecls(json, subjects) { "package org.example.screens\nfun helper() {}\n" }
    val reason = (derived as IosDeltaDeclsDerivation.Unavailable).reason
    assertTrue(reason, reason.contains("Utils.kt"))
    assertTrue(reason, reason.contains("no reloadable composable"))
  }

  @Test
  fun `a NEW file is invisible, which is the warm-restart case the router already names`() {
    // It is not in the previous stamp, so nothing here can see it, and a declaration new in this build
    // has no `blockFor` site in the running image at all, which ③ refuses by name.
    val path = "/src/HomeScreen.kt"
    val json = manifest(sources = listOf(path to fp(screenSource)))
    val derived = deriveIosDeltaDecls(json, subjects) { if (it == path) screenSource else "brand new" }
    assertTrue(derived is IosDeltaDeclsDerivation.Unavailable)
  }

  // ── the source scanner, whose two failure directions are both fall-backs ───────────────────────────

  @Test
  fun `the package is read from the file, root package included`() {
    assertEquals("org.example.screens", packageOf(screenSource))
    assertEquals("", packageOf("fun x() {}"))
    assertEquals("com.foo.bar", packageOf("package `com`.`foo`.bar\n"))
  }

  @Test
  fun `a declared non-Unit result is what makes a composable a value composable`() {
    fun returns(source: String): Boolean {
      val close = matchingParen(source, source.indexOf('('))!!
      return declaredReturnsValue(source, close)
    }
    assertTrue(returns("fun a(): Dp = 1.dp"))
    assertTrue(returns("fun a() = 1.dp"))
    assertFalse(returns("fun a() { }"))
    assertFalse(returns("fun a(): Unit { }"))
    assertTrue(returns("fun a(): UnitOfWork { }"))
    // A comment between the parameter list and the type is not the answer.
    assertTrue(returns("fun a() /* c */ : Dp = 1.dp"))
    assertFalse(returns("fun a() // c\n{ }"))
    // A nested parenthesis in the parameter list does not end it early.
    assertTrue(returns("fun a(f: (Int) -> Unit): Dp = 1.dp"))
  }

  @Test
  fun `modifiers do not hide a top-level declaration, and an unknown one drops it out of scope`() {
    // Blanking the modifier run rather than enumerating permutations inside the head regex: an unknown
    // modifier leaves the keyword indented, so the declaration falls out (a fall-back), instead of the
    // regex matching something it should not.
    val names = topLevelDeclarationsOf(
      """
      package p
      internal expect fun A()
      private inline fun B()
      val C: Int = 1
      """.trimIndent(),
    ).map { it.name }
    assertEquals(listOf("A", "B", "<get-C>"), names)
  }

  @Test
  fun `a property contributes the accessor name a subject key actually spells`() {
    assertEquals(
      listOf("<get-DayDateStyle>"),
      topLevelDeclarationsOf("package p\nval DayDateStyle: TextStyle = x\n").map { it.name },
    )
  }

  @Test
  fun `a @Composable val is seen in the shape one is actually written in`() {
    // A composable property cannot have an initializer, so the declaration line carries neither `:` nor
    // `=`: the type is inferred from an indented `@Composable get()`. Requiring one of those two
    // characters would make such accessor subjects invisible.
    assertEquals(
      listOf("<get-DayDateStyle>"),
      topLevelDeclarationsOf(
        "package p\nprivate val DayDateStyle\n    @Composable\n    get() = TextStyle()\n",
      ).map { it.name },
    )
  }

  @Test
  fun `a @Composable val getter is CARRIED, and that is checked rather than assumed`() {
    // The entry generator can qualify a module from accessor keys alone (`declaredFqNamesOf` answers for
    // accessors and `entryOwnerOf` elects the minimum key), so a getter subject belongs in the set.
    val source = "package org.example.screens\nprivate val topInset\n  @Composable\n  get() = 12.dp\n"
    val json = manifest(sources = listOf("/src/Insets.kt" to fp("stale")))
    assertEquals(
      IosDeltaDeclsDerivation.Derived(listOf("org.example.screens.<get-topInset>()")),
      deriveIosDeltaDecls(json, listOf("org.example.screens.<get-topInset>()")) { source },
    )
  }

  @Test
  fun `the type-parameter list is captured, not silently consumed`() {
    val decls = topLevelDeclarationsOf(
      """
      package p
      fun A()
      fun <T : Any> B()
      val C: Int = 1
      """.trimIndent(),
    )
    assertEquals(listOf(false, true, false), decls.map { it.declaresTypeParameters })
  }

  // ── which invocations may derive at all ────────────────────────────────────────────────────────────

  @Test
  fun `only a FAST reload request turns the derivation on`() {
    val fast = "hotswanReloadIosSimulatorArm64Fast"
    assertTrue(iosDeltaAutoDerivationRequested(listOf(":app:shared:$fast"), fast))
    assertTrue(iosDeltaAutoDerivationRequested(listOf(fast), fast))
    assertTrue(iosDeltaAutoDerivationRequested(listOf("clean", ":a:b:$fast"), fast))
    // The full leg does not: a delta produced there would be produced after the relink it exists to
    // replace.
    assertFalse(iosDeltaAutoDerivationRequested(listOf(":app:shared:hotswanReloadIosSimulatorArm64"), fast))
    // An ordinary app build must not generate an install entry into the klib that ships.
    assertFalse(
      iosDeltaAutoDerivationRequested(listOf(":app:shared:embedAndSignAppleFrameworkForXcode"), fast),
    )
    assertFalse(iosDeltaAutoDerivationRequested(emptyList(), fast))
    // A different target's fast task is a different name and must not open this target's door.
    assertFalse(
      iosDeltaAutoDerivationRequested(listOf(":app:shared:hotswanReloadIosArm64Fast"), fast),
    )
  }

  @Test
  fun `a HYPHEN in the module path does not switch the whole derivation off`() {
    // A hyphenated project path must not be truncated at the `-`. Because this reads the invocation's
    // request rather than each project's own name, a truncated path would disable the derivation for
    // every project in that build, silently.
    val fast = "hotswanReloadIosSimulatorArm64Fast"
    assertTrue(iosDeltaAutoDerivationRequested(listOf(":app:ui-components:$fast"), fast))
    assertTrue(iosDeltaAutoDerivationRequested(listOf(":my-app:feature-home:$fast"), fast))
    // ...and the exclusions still hold for a hyphenated path.
    assertFalse(
      iosDeltaAutoDerivationRequested(listOf(":app:ui-components:hotswanReloadIosSimulatorArm64"), fast),
    )
  }
}
