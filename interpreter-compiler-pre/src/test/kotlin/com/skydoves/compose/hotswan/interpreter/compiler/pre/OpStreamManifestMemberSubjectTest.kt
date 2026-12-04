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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * **A member `@Composable` is a manifest subject, and the class-level fallback keeps its teeth.**
 *
 * A `@Composable` declared in a class, an `object`, a `companion object` or a nested class gets an
 * op-stream and a funKey in `op-stream-manifest.json`, so its edits can ride the socket instant tier,
 * which installs by funKey, instead of the slower delta/relink tier.
 *
 * A producer that claims coverage nothing can install is worse than no coverage: the host says the edit
 * shipped and the screen does not change. The three properties that make this safe, one test group each:
 *
 *  1. **the key is the adapter's**: a member's subject key is `demo.Card.Content(kotlin.String)`, the
 *     string `FunKey.hotswanReloadableSubjectKey` writes into `op-stream-adapter-subjects.json` for the
 *     same declaration, with the dispatch receiver deliberately absent from the signature on both sides.
 *     The two halves are separate compiler plugins on separate classpaths, so the fixture and the expected
 *     keys are one literal ([MemberSubjectKeyMirror]) asserted here and in `:interpreter-compiler`'s
 *     `RealComposeMemberSubjectKeyParityTest`;
 *  2. **the class-level fallback still fires on every non-composable edit** (a helper method, a property,
 *     an `init` block, a constructor, a nested class's own body). This stops "I edited the helper my
 *     composable calls" from being reported as a successful instant reload over a stale screen;
 *  3. **a member of an anonymous or local class is never a subject**: its fq-name does not identify it,
 *     so its key would be shared, and the adapter refuses the identical shape.
 *
 * Real Compose lowering throughout ([RealComposePreK2Compiler]): the stub vantage does not model a member
 * `@Composable`'s `$composer` threading, and a fixture that passed there could pass for the wrong reason.
 */
class OpStreamManifestMemberSubjectTest {

  @get:Rule val tmp = TemporaryFolder()

  // ── 1. the subject set and its keys ──────────────────────────────────────────────────────────────────

  @Test fun `a member composable of a class, object, companion and nested class is a covered subject`() {
    val decls = declsOf(manifestFor("keys", MemberSubjectKeyMirror.FIXTURE))

    for (key in MemberSubjectKeyMirror.GOLDEN_MEMBER_KEYS) {
      assertEquals(
        "`$key` must be a COVERED manifest subject — if the producer does not walk into a class, " +
          "no member composable has an op-stream and every edit to one falls to the slow tier. Decls " +
          "were ${decls.keys}",
        true,
        decls[key]?.covered,
      )
    }
    assertEquals(
      "…and the TOP-LEVEL control must keep the coverage it always had, or the member keys were bought " +
        "by moving the formula for everything else. Decls were ${decls.keys}",
      true,
      decls[MemberSubjectKeyMirror.GOLDEN_TOP_LEVEL_KEY]?.covered,
    )
  }

  /**
   * The op-stream is filed under `key.hashCode()`, and that int is what the device installs by. Pinning the
   * literal ints (not just the strings) is what stops a formula drift hiding behind an edited golden.
   */
  @Test fun `each member subject has a composables entry under the pinned funKey`() {
    val manifest = manifestFor("funkeys", MemberSubjectKeyMirror.FIXTURE)

    assertEquals(
      "the pinned funKeys must be exactly the golden key strings' hashCodes, or the two literals have " +
        "drifted apart inside the mirror itself",
      MemberSubjectKeyMirror.GOLDEN_MEMBER_KEYS.map { it.hashCode() },
      MemberSubjectKeyMirror.GOLDEN_MEMBER_FUN_KEYS,
    )
    for (funKey in MemberSubjectKeyMirror.GOLDEN_MEMBER_FUN_KEYS) {
      assertTrue(
        "`composables[]` must carry an op-stream under funKey $funKey — a `reloadableDecls` row with no " +
          "stream is a covered claim the socket push cannot honour. Manifest was:\n$manifest",
        manifest.contains("\"funKey\": $funKey,"),
      )
    }
  }

  /** The class row itself must survive, and must stay uncovered: it is the fallback, not a subject. */
  @Test fun `the enclosing class keeps its own uncovered row`() {
    val decls = declsOf(manifestFor("classrow", MemberSubjectKeyMirror.FIXTURE))

    for (cls in listOf("demo.Panel", "demo.Card")) {
      assertEquals(
        "`$cls` must still have a row, and it must be `covered=false`: it is what forces the safe fallback " +
          "for everything inside the class that has no subject key of its own. Decls were ${decls.keys}",
        false,
        decls[cls]?.covered,
      )
    }
  }

  // ── 2. the class-level fallback ──────────────────────────────────────────────────────────────────────

  /**
   * The fixture for the fallback group: one covered member composable surrounded by every kind of
   * non-composable member an edit could land in.
   */
  private val fallbackFixture = """
    package demo

    import androidx.compose.runtime.Composable

    @Composable fun Leaf(tag: String) { }

    class Screen(private val seed: String) {

      private val prefix: String = "p"

      init {
        require(seed.isNotEmpty())
      }

      fun helper(): String = "helper-v1"

      class Nested {
        fun deepHelper(): String = "deep-v1"
      }

      @Composable fun Body() { Leaf("body-v1") }
    }
  """.trimIndent()

  /**
   * The speed half: an edit to the covered member's own body moves that member's row and nothing else, so
   * the gate sees one `changedReloadable` key and takes the socket leg.
   */
  @Test fun `a member body edit moves that member's row and leaves the class fallback row alone`() {
    val before = declsOf(manifestFor("body-before", fallbackFixture))
    val after = declsOf(manifestFor("body-after", fallbackFixture.replace("body-v1", "body-v2")))

    assertNotEquals(
      "the edited member's own row MUST move, or the push carries a stale op-stream under a fingerprint " +
        "that says nothing changed",
      before.fp("demo.Screen.Body()"),
      after.fp("demo.Screen.Body()"),
    )
    assertEquals(
      "…and the class fallback row must NOT move, or the member gains a key and still cannot ride the " +
        "instant tier: the gate would see a changed `covered=false` declaration and refuse. This is the " +
        "whole speed benefit of member subjects.",
      before.fp("demo.Screen"),
      after.fp("demo.Screen"),
    )
  }

  /**
   * Every non-composable member is invisible to the socket push (no subject key, no op-stream), so if an
   * edit to one stopped moving the class row, the gate would green-light an instant reload that carries
   * nothing for it and the screen would keep the old behaviour. A helper the composable calls is the exact
   * shape that makes that a user-visible lie.
   */
  @Test fun `an edit to any non-composable member still moves the class fallback row`() {
    val baseline = declsOf(manifestFor("fb-base", fallbackFixture))

    val edits = mapOf(
      "a helper method the composable can call" to ("helper-v1" to "helper-v2"),
      "a property initializer" to ("""private val prefix: String = "p"""" to """private val prefix: String = "q""""),
      "an `init` block" to ("require(seed.isNotEmpty())" to "require(seed.length >= 0)"),
      "a constructor parameter" to (
        "class Screen(private val seed: String)" to "class Screen(private val seed: CharSequence)"
        ),
      "a NESTED class's own helper" to ("deep-v1" to "deep-v2"),
      "the whitespace between two members" to ("fun helper()" to "\n  fun helper()"),
    )
    for ((what, edit) in edits) {
      val (from, to) = edit
      val edited = fallbackFixture.replace(from, to)
      assertNotEquals("the fixture edit for $what must actually change the source", fallbackFixture, edited)
      val after = declsOf(manifestFor("fb-${what.hashCode()}", edited))
      assertNotEquals(
        "editing $what must still move `demo.Screen`'s row. It has no subject key, so nothing else in the " +
          "manifest can report the change — if this row stops moving, the gate reports a successful " +
          "instant reload over a screen that still runs the old code.",
        baseline.fp("demo.Screen"),
        after.fp("demo.Screen"),
      )
    }
  }

  /**
   * **The residual-text half, isolated.**
   *
   * Every edit in the case above sits before the covered member, so it shifts that member's offsets and the
   * `holes:<start>-<end>` header alone reports the change; the class's own spliced text is never tested
   * there. A helper declared after the last covered member shifts no hole offset at all, so only the
   * residual text can report it.
   */
  @Test fun `an edit AFTER the last covered member still moves the class fallback row`() {
    val fixture = """
      package demo

      import androidx.compose.runtime.Composable

      @Composable fun Leaf(tag: String) { }

      class Screen {
        @Composable fun Body() { Leaf("body") }

        fun trailingHelper(): String = "trail-v1"
      }
    """.trimIndent()
    val baseline = declsOf(manifestFor("trail-base", fixture))
    val edited = fixture.replace("trail-v1", "trail-v2")
    assertNotEquals("the fixture edit must actually change the source", fixture, edited)
    val after = declsOf(manifestFor("trail-edit", edited))

    assertNotEquals(
      "a helper declared AFTER the covered member shifts no hole offset, so ONLY the class's spliced " +
        "residual text can report this edit. If this row stops moving, an edit to that helper reads as a " +
        "successful instant reload over a screen still running the old code.",
      baseline.fp("demo.Screen"),
      after.fp("demo.Screen"),
    )
    // …and the complement, so this cannot pass by the residue simply hashing everything again: the covered
    // member's own row is outside the edit and must not move.
    assertEquals(
      "the trailing helper is outside the member's own span, so the member row must stay put",
      baseline.fp("demo.Screen.Body()"),
      after.fp("demo.Screen.Body()"),
    )
  }

  /**
   * The complement of the fingerprint arithmetic: the class row is uncovered, so a moved fingerprint on it
   * is what the gate calls `notCovered` and refuses on. Asserting the flag here means the test above is
   * about a row the gate actually treats as a fallback, not merely about a hash that moved.
   */
  @Test fun `the class fallback row that moves is an uncovered one`() {
    val decls = declsOf(manifestFor("fb-flag", fallbackFixture))
    assertEquals(
      "`demo.Screen` must be `covered=false`; a covered row moving is a `changedReloadable`, which the " +
        "gate ALLOWS — the exact opposite outcome. Decls were ${decls.keys}",
      false,
      decls["demo.Screen"]?.covered,
    )
  }

  // ── 3. byte-identity where nothing was covered ───────────────────────────────────────────────────────

  /**
   * A class with no covered member hashes the whole source span, through the same helper. Re-derived
   * independently here (`sha256Hex` over the substring) rather than compared to a captured golden, so the
   * assertion pins the formula and not one compile's output.
   */
  @Test fun `a class with no covered member still hashes its whole source span`() {
    val fixture = """
      package demo

      import androidx.compose.runtime.Composable

      @Composable fun Leaf(tag: String) { }

      class Holder {
        var text: String = ""
        fun touch(): String = text
      }
    """.trimIndent()
    val decls = declsOf(manifestFor("whole-span", fixture))

    assertEquals(
      "a class the walk found no covered member in must be fingerprinted by its WHOLE source span, " +
        "byte-identically to the plain whole-span hash. Decls were ${decls.keys}",
      OpStreamManifestWriter.sha256Hex(spanOf(fixture, "class Holder {")),
      decls.fp("demo.Holder"),
    )
  }

  /**
   * …and the same when the class does hold a `@Composable` whose body bailed. Nothing was subtracted, so
   * nothing may move: a bailed member is exactly the case where the class row is the only thing that can
   * report an edit to it.
   */
  @Test fun `a class whose composable member bailed still hashes its whole source span`() {
    val fixture = """
      package demo

      import androidx.compose.runtime.Composable

      fun sideEffect(): Any = Unit

      class Bailing {
        @Composable fun Body() { sideEffect() }
      }
    """.trimIndent()
    val decls = declsOf(manifestFor("bailed-span", fixture))

    assertEquals(
      "a BAILED member composable must be `covered=false` — a covered claim with no stream is the " +
        "silent-stale this whole gate exists to prevent. Decls were ${decls.keys}",
      false,
      decls["demo.Bailing.Body()"]?.covered,
    )
    assertEquals(
      "…and because nothing was subtracted, the class row must still be the whole span",
      OpStreamManifestWriter.sha256Hex(spanOf(fixture, "class Bailing {")),
      decls.fp("demo.Bailing"),
    )
  }

  // ── 4. what must never become a subject ──────────────────────────────────────────────────────────────

  /**
   * A member of an anonymous or local class has an fq-name that does not identify it within its file, so
   * two of them mint the same key string; `ReloadableAdapterInjector` refuses the identical shape via
   * `addressableReceiverClassOf`, and a producer that admitted it would publish a stream under a key that
   * can address the wrong body.
   */
  @Test fun `a member of an anonymous or local class is never a subject`() {
    val fixture = """
      package demo

      import androidx.compose.runtime.Composable

      @Composable fun Leaf(tag: String) { }

      interface Provider {
        @Composable fun Item(tag: String)
      }

      val first: Provider = object : Provider {
        @Composable override fun Item(tag: String) { Leaf(tag) }
      }

      val second: Provider = object : Provider {
        @Composable override fun Item(tag: String) { Leaf(tag) }
      }

      @Composable fun HostWithLocalClass(tag: String) {
        class Local {
          @Composable fun Nested(t: String) { Leaf(t) }
        }
        Leaf(tag)
      }
    """.trimIndent()
    val decls = declsOf(manifestFor("anon", fixture))

    // The whole row set, spelled out: the two `object : Provider` overrides and `Local.Nested` are absent,
    // and `demo.Leaf` / `demo.Provider.Item` are present, so the absence is not the walk having skipped the
    // file. `demo.first` / `demo.second` are the properties holding the anonymous objects; their rows are
    // what still force the fallback when either object's body is edited.
    assertEquals(
      "exactly these rows, and no member of an anonymous or local class among them: the two `object : " +
        "Provider` literals share one fq-name, so a row for either could answer for the other, and a " +
        "local class's name is not unique within its file either.",
      listOf(
        "demo.HostWithLocalClass(kotlin.String)",
        "demo.Leaf(kotlin.String)",
        "demo.Provider",
        "demo.Provider.Item(kotlin.String)",
        "demo.first",
        "demo.second",
      ),
      decls.keys.sorted(),
    )
  }

  // ── 5. what a member subject's body may reference ────────────────────────────────────────────────────

  /**
   * The one shape that would make a member subject a false-covered stream, and the gate that stops it.
   *
   * `ComposableThunkInjector`'s composable-exit invoker is a receiverless static call, so it never
   * registers an exit for a member `@Composable`. If `Obj.A`'s stream carried an `OP_INVOKE_COMPOSABLE` id
   * for `Obj.B`, it would resolve to nothing at install: pushed on every reload, rejected on every reload,
   * reported as a reload the screen never performs. `MemberComposableExitAbsenceTest` in
   * `:interpreter-compiler` reads the generated registrar's constant pool and shows
   * `demo.Obj.B(kotlin.String)`'s id is absent while `demo.Leaf(kotlin.String)`'s is present.
   *
   * So the producer refuses it, and the sibling that calls only a top-level composable is the control that
   * proves the refusal is about the callee's receiver and not about members in general.
   */
  @Test fun `a member composable that invokes a sibling member is refused, its top-level-calling twin is not`() {
    val fixture = """
      package demo

      import androidx.compose.runtime.Composable

      @Composable fun Leaf(tag: String) { }

      object Obj {
        @Composable fun CallsSibling(tag: String) { CallsTopLevel(tag) }
        @Composable fun CallsTopLevel(tag: String) { Leaf(tag) }
      }
    """.trimIndent()
    val r = compile("member-callee", fixture)
    val decls = declsOf(r.opStreamManifest.readText())
    val sidecar = File(r.moduleBuildDir, ProducerExclusionsWriter.RELATIVE_PATH).readText()

    assertEquals(
      "a member composable whose body invokes ANOTHER member composable must be UNCOVERED: no EXIT is " +
        "registered for a dispatch-receiver callee, so its op-stream would install-reject on device and " +
        "be reported as a reload that happened. Decls were ${decls.keys}",
      false,
      decls["demo.Obj.CallsSibling(kotlin.String)"]?.covered,
    )
    assertTrue(
      "…and the refusal must be recorded under its own reason code, not folded into a body bail. " +
        "Sidecar was:\n$sidecar",
      "MEMBER_COMPOSABLE_CALLEE" in sidecar,
    )
    assertEquals(
      "the CONTROL must stay covered — the refusal is about the CALLEE's dispatch receiver, not about " +
        "member composables, and member subjects are worth nothing if a member that calls a top-level composable is " +
        "refused too. Decls were ${decls.keys}",
      true,
      decls["demo.Obj.CallsTopLevel(kotlin.String)"]?.covered,
    )
  }

  // ── harness ──────────────────────────────────────────────────────────────────────────────────────────

  private class Decl(val fp: String, val covered: Boolean)

  private val declRowRegex =
    // Tolerant of fields after `covered`/`sigFp` on purpose: these tests pin what a decl means (its key,
    // fingerprint and coverage), not the row's trailing shape, so an additive schema change (for example
    // an optional `source` field) must not empty every parse.
    Regex("""\{"key": "([^"]*)", "fp": "([0-9a-f]+)", "covered": (true|false)(?:, "sigFp": "([0-9a-f]+)")?[^}]*}""")

  private fun declsOf(manifestText: String): Map<String, Decl> =
    declRowRegex.findAll(manifestText)
      .associate { m -> m.groupValues[1] to Decl(m.groupValues[2], m.groupValues[3] == "true") }

  private fun Map<String, Decl>.fp(key: String): String =
    this[key]?.fp ?: error("no `reloadableDecls[]` row for `$key`; rows were $keys")

  /**
   * The source text of the declaration that starts at [head] and ends at the file's last `}`. The fixtures
   * in this file are written so the class under test is the final declaration, which makes this a faithful
   * stand-in for the IR's `startOffset..endOffset` without parsing Kotlin.
   */
  private fun spanOf(fixture: String, head: String): String {
    val start = fixture.indexOf(head)
    check(start >= 0) { "fixture does not contain `$head`" }
    val end = fixture.lastIndexOf('}')
    check(end > start) { "fixture has no closing brace after `$head`" }
    return fixture.substring(start, end + 1)
  }

  private fun manifestFor(name: String, fixture: String): String =
    compile(name, fixture).opStreamManifest.readText()

  private fun compile(name: String, fixture: String): RealComposePreK2Compiler.Result {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder(name),
      moduleName = "pre-member-subject-$name".replace("[^A-Za-z0-9-]".toRegex(), ""),
      sources = mapOf("Screen.kt" to fixture),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    assertTrue(
      "the manifest must be written to ${r.opStreamManifest}; messages were ${r.messages}",
      r.opStreamManifest.isFile,
    )
    return r
  }
}
