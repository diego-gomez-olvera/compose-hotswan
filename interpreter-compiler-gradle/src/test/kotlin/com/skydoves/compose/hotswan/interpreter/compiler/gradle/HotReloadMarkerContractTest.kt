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

import org.gradle.api.logging.LogLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * The `hotReload: ...` marker and log-level contract between the Gradle task and the IDE.
 *
 * (1) The IDE invokes Gradle with `-q` and derives the reload outcome by regex-scanning stdout for
 * `hotReload: ...` markers; with no marker it would report a green `reloaded (0 class(es))` over an edit
 * that never applied. Gradle's level order is `DEBUG < INFO < LIFECYCLE < WARN < QUIET < ERROR`, so
 * `logger.warn` is below the `-q` threshold and dropped: every outcome marker must be emitted at
 * `logger.quiet` or thrown.
 *
 * (1c) [HotReloadMarkers.CAPABILITY] is the version handshake that lets the IDE treat "exit 0 with no
 * outcome marker" as a failure only for plugins that emit markers reliably, so both version-skew
 * directions stay safe. Its spelling and its unconditional, first-statement position are frozen here.
 *
 * (2) `useAdbForwarding` is `false` for the JVM desktop leg (in-process server on loopback, no device), so
 * socket-failure remedies there must not prescribe `adb`.
 *
 * The text assertions replicate the IDE's regexes (the [HotReloadService] side) verbatim, so a prefix edit
 * fails loudly instead of silently un-matching the parser. The level assertions scan the source of `HotReloadTask.kt`, because a live `HotReloadTask`
 * cannot be driven through `push()` in a unit-test JVM (it needs a build service, real task inputs and a
 * live socket; see [InterpreterDesktopPlatformGateTest] and [InterpreterDebugOnlyTest]).
 */
class HotReloadMarkerContractTest {

  // ── (1a) marker text, byte-identical to what the IDE parser matches ──────────────────────

  @Test fun `applied marker is exactly what the IDE reloadedCount regex captures`() {
    val line = HotReloadMarkers.applied(7, HotReloadMarkers.LEG_ANDROID)
    assertEquals("hotReload: applied — reloadedCount=7 leg=android", line)
    assertEquals(
      "7",
      Regex("hotReload: applied — reloadedCount=(\\d+)").find(line)?.groupValues?.get(1),
    )
  }

  /**
   * The leg tag's spelling is a wire contract with the IDE. `ReloadLegPlan` matches the whole
   * whitespace-delimited token ([IDE_LEG_TAG]) and maps it by `lowercase()` to exactly `android` or
   * `desktop`; anything else is evidence against attribution, not a fallback. So the two tokens, the
   * `leg=` key, the single separating space and the after-the-count position are all pinned here.
   *
   * The consumer's pattern is replicated verbatim below, so a change on either side breaks something.
   * Whitespace-delimiting (rather than `\b`, which fires after `/`, `:`, `.` and `-`) makes [applied]'s
   * trailing token the only thing on the line that can be read as a leg tag, provided the line stays
   * closed, which the next test enforces.
   */
  @Test fun `the leg tag is a suffix, is spelled android or desktop, and perturbs no existing parse`() {
    assertEquals("android", HotReloadMarkers.LEG_ANDROID)
    assertEquals("desktop", HotReloadMarkers.LEG_DESKTOP)
    // `useAdbForwarding` is the discriminator: adb means the Android device leg, no adb the desktop leg.
    assertEquals("android", HotReloadMarkers.legTag(useAdbForwarding = true))
    assertEquals("desktop", HotReloadMarkers.legTag(useAdbForwarding = false))
    assertEquals(
      "hotReload: applied — reloadedCount=4 leg=desktop",
      HotReloadMarkers.applied(4, HotReloadMarkers.LEG_DESKTOP),
    )
    // The tag rides after the count. The IDE's primary parser pins the contiguous head+count literal,
    // so an infix would silently un-match it; assert the contiguity survives, and the count with it.
    val tagged = HotReloadMarkers.applied(148, HotReloadMarkers.legTag(useAdbForwarding = true))
    assertTrue(tagged, tagged.contains("hotReload: applied — reloadedCount=148"))
    assertTrue(tagged, tagged.endsWith(" leg=android"))
    assertEquals(
      "148",
      Regex("hotReload: applied — reloadedCount=(\\d+)").find(tagged)?.groupValues?.get(1),
    )
    // ...and the IDE's own leg-tag regex reads back exactly the token we emitted. (That it reads back
    // exactly once is clause (d) of the closed-line test below.)
    assertEquals("android", IDE_LEG_TAG.find(tagged)?.groupValues?.get(1))
  }

  /**
   * The invariant the IDE's leg-tag parse rests on.
   *
   * `ReloadLegPlan` reads the leg off this line by scanning for a whitespace-delimited `leg=...`, and
   * `parseReloadOutcome` reads the class count with `hotReload: applied[^\n]*?reloadedCount=(\d+)` over
   * the whole combined stdout. Both are sound only while the line is closed: every character comes from
   * [HotReloadMarkers.applied]'s own literal, a decimal count, or a frozen leg token. One free-text segment
   * (a path such as `/Users/x/leg=desktop/...`, or the app's `message`) and the IDE names the wrong
   * platform or reports the wrong count.
   *
   * This is deliberately not a literal pin, which would decay into a formatting test. It asserts
   * provenance, read off the source: (a) the parameter types, (b) the interpolations (declared parameters
   * only), (c) the binding of the single text-typed parameter at the call site (the total `Boolean` to
   * token helper), (d) the emitted bytes, and (e) that the head is constructed exactly once, since the IDE
   * selects lines by `startsWith` on the head and a second builder would escape (a) to (d).
   *
   * These clauses read source text, and the build cache serves the test task from cache when a
   * comment-only edit leaves the bytecode unchanged, so mutation checks need `--no-build-cache`.
   */
  @Test fun `the applied line is CLOSED — only machine-generated tokens may reach it`() {
    val code = codeOf(hotReloadTaskSource())
    val member = memberSource(code, APPLIED_SIGNATURE)
    val declaration = member.substringAfter(APPLIED_SIGNATURE)
    val body = declaration.substringAfter("):")
    // Guard the guard: a scan that silently matched nothing is indistinguishable from a passing one.
    assertTrue(
      "the `applied` builder no longer looks like `$APPLIED_SIGNATURE…): String = \"hotReload: applied …\"` " +
        "— this pin cannot read it and must not pass vacuously. Read:\n$member",
      declaration.contains("):") && body.contains("hotReload: applied"),
    )

    // (a) Parameters. An `Int` renders as digits: it cannot carry a space, a `leg=` or a `reloadedCount=`.
    //     A `String` can, so exactly one is tolerated: the leg token, closed by (c). Anything else (a
    //     `List<String>`, a `File`, a `CharSequence`) is free text.
    val params = declaration.substringBefore("):").split(',').map { it.trim() }.filter { it.isNotEmpty() }
    assertTrue("no parameters could be read from `$declaration`", params.isNotEmpty())
    val types = params.map { it.substringAfter(':').substringBefore('=').trim() }
    for (type in types) {
      assertTrue(
        "`$type` can carry a path, a module name or a server message onto a line the IDE scans as a " +
          "whole for `leg=` and `reloadedCount=`. Only $MACHINE_TOKEN_TYPES render as machine tokens; " +
          "the single leg-token `String` is the one exception, and (c) below is what closes it. " +
          "Parameters: $params",
        type == "String" || type in MACHINE_TOKEN_TYPES,
      )
    }
    val textTyped = types.withIndex().filter { it.value !in MACHINE_TOKEN_TYPES }
    assertTrue(
      "at most ONE text-typed parameter may exist (the leg token). A second one is free text by " +
        "definition — there is no helper closing its value domain. Parameters: $params",
      textTyped.size <= 1,
    )

    // (b) Interpolations. Only declared parameters: a `${...}` expression or a file-level constant can
    //     compute anything at all, including the user's project directory.
    val names = params.map { it.substringBefore(':').trim() }
    val braced = Regex("""\$\{([^}]*)}""").findAll(body).map { it.groupValues[1].trim() }.toList()
    val bare = Regex("""\$([A-Za-z_][A-Za-z0-9_]*)""").findAll(body).map { it.groupValues[1] }.toList()
    assertTrue("the template interpolates nothing — this pin would be vacuous. Body:$body", bare.size + braced.size > 0)
    for (interpolated in braced + bare) {
      assertTrue(
        "`\$$interpolated` is not one of `applied`'s own parameters $names, so its value does not come " +
          "from this call — a file-level constant or an expression can put anything on the line. Body:$body",
        interpolated in names,
      )
    }

    // (c) The text-typed parameter's binding. `leg: String` is closed only because the call site fills it
    //     from the total `Boolean` to frozen-token helper. A caller passing a module path satisfies (a)
    //     and (b) and still puts a second `leg=` on the line.
    if (textTyped.isNotEmpty()) {
      val callSites = callWindows(code, APPLIED_CALL).map { it.substringAfter(APPLIED_CALL) }
      assertEquals(
        "expected exactly one `$APPLIED_CALL` call site; a new one must be checked by this pin too",
        1,
        callSites.size,
      )
      val args = topLevelArgs(callSites.single())
      assertEquals("one argument per parameter — args $args vs params $params", params.size, args.size)
      val legArgument = args[textTyped.single().index]
      assertTrue(
        "the leg argument must come from the total `legTag(Boolean)` helper, whose whole value domain is " +
          "the two frozen tokens. `$legArgument` is not that call, so the one text-typed parameter of a " +
          "line the IDE scans for `leg=` is being filled from somewhere this test cannot bound.",
        LEG_ARGUMENT.matches(legArgument),
      )
    }

    // (d) The bytes. (a) to (c) close the line's provenance; this reads what it actually emits. The
    //     consumer takes the leftmost delimited `leg=`, so a second delimited token anywhere on the line
    //     silently decides the platform, and unlike (a) to (c) that can be introduced by the literal alone.
    for (leg in listOf(HotReloadMarkers.LEG_ANDROID, HotReloadMarkers.LEG_DESKTOP)) {
      val line = HotReloadMarkers.applied(148, leg)
      assertEquals(
        "exactly one `leg=` token may be readable on the line the IDE parses: $line",
        listOf(leg),
        IDE_LEG_TAG.findAll(line).map { it.groupValues[1] }.toList(),
      )
    }

    // (e) One builder owns the head. (a) to (d) are keyed on this builder's name, and the IDE selects what
    //     to leg-parse with `startsWith("hotReload: applied")`, so a sibling such as
    //     `fun appliedFor(reloadedCount: Int, modulePath: String)` would inherit the contract while
    //     escaping every clause above.
    val headSites = code.split(APPLIED_HEAD_LITERAL).size - 1
    assertEquals(
      "`$APPLIED_HEAD_LITERAL` must be constructed in exactly ONE place. Every line carrying this head " +
        "is leg-parsed by the IDE, so a second builder with it would be covered by no clause of this " +
        "test — all of which are keyed on `$APPLIED_SIGNATURE` / `$APPLIED_CALL`. Extend the clauses " +
        "above to the new builder, or give it a head of its own.",
      1,
      headSites,
    )
  }

  @Test fun `nothing-applied marker keeps its prefix and names the classes to reinstall`() {
    assertEquals(
      "hotReload: nothing-applied — no class was reloaded; reinstall the APK to pick up: " +
        "com/x/R\$string, com/x/R\$id.",
      HotReloadMarkers.nothingApplied(listOf("com/x/R\$string", "com/x/R\$id"), null),
    )
    // A blank or absent server message must not leave a dangling separator.
    assertEquals(
      "hotReload: nothing-applied — no class was reloaded; reinstall the APK to pick up: A.",
      HotReloadMarkers.nothingApplied(listOf("A"), "   "),
    )
    // A present server message is appended after a single space.
    assertEquals(
      "hotReload: nothing-applied — no class was reloaded; reinstall the APK to pick up: A. skipped 1 R class",
      HotReloadMarkers.nothingApplied(listOf("A"), "skipped 1 R class"),
    )
  }

  @Test fun `nothing-applied marker is captured by the IDE regex`() {
    val line = HotReloadMarkers.nothingApplied(listOf("com/x/R\$id"), "reinstall required")
    val captured = Regex("hotReload: nothing-applied — ([^\\n]+)").find(line)?.groupValues?.get(1)
    assertNotNull("the IDE's nothing-applied regex must still match", captured)
    assertTrue(captured!!.contains("com/x/R\$id"))
  }

  @Test fun `partial marker is captured by the IDE regex`() {
    val line = HotReloadMarkers.partial("skipped 2 R-referencing class(es)")
    assertEquals("hotReload: partial — skipped 2 R-referencing class(es)", line)
    assertEquals(
      "skipped 2 R-referencing class(es)",
      Regex("hotReload: partial — ([^\\n]+)").find(line)?.groupValues?.get(1),
    )
  }

  @Test fun `no-classes markers carry the new machine-readable prefix`() {
    val benign = HotReloadMarkers.noClasses("/w/build/hotswan-v2/interp/debug")
    assertTrue(
      "the empty-gather outcome must be distinguishable from 'no output at all'",
      benign.startsWith("hotReload: no-classes — "),
    )
    // The human-readable remainder names the directory and the tasks that should have filled it.
    assertTrue(benign.contains("no .class files under /w/build/hotswan-v2/interp/debug"))
    assertTrue(benign.contains("extract<Variant>InterpClasses"))
    assertTrue(benign.contains("rewrite<Variant>SuspendLambdaShims"))

    val unreadable = HotReloadMarkers.noClassesUnreadable(3)
    assertTrue(unreadable.startsWith("hotReload: no-classes — "))
    assertTrue(unreadable.contains("3 gathered .class file(s)"))
  }

  /**
   * "The device already has all of this" must not borrow the extract's diagnostic.
   *
   * The benign empty-gather shape: the dirs were full and the session-gated already-delivered filters
   * emptied them, which is the ordinary shape of a re-run reload with no source change.
   * [HotReloadMarkers.noClasses] answers a build question ("did `extract<Variant>InterpClasses` run?")
   * that is wrong there.
   *
   * The head must stay `no-classes`: the IDE renders that channel as a benign green with count 0, and a
   * new head would read as "exit 0 with no outcome marker", a false red under the strict rule.
   */
  @Test fun `the already-delivered empty gather says so, under the same no-classes head`() {
    val line = HotReloadMarkers.noClassesAlreadyDelivered(42)
    assertTrue(
      "must keep the IDE's benign no-classes head (a new head would read as 'no outcome' = red)",
      line.startsWith("hotReload: no-classes — "),
    )
    assertTrue("must state that there was nothing to do", line.contains("nothing to do"))
    assertTrue("must name how many classes the device already holds", line.contains("42 class(es)"))
    assertFalse(
      "must NOT reproduce the extract's diagnostic — nothing is wrong with the build here",
      line.contains("extract<Variant>InterpClasses"),
    )
  }

  /**
   * ...and it must be wired to the right branch. The already-delivered wording is chosen on the thinned
   * gather being empty; keying it on `classFiles` would claim "the device already has everything" over a
   * push that `-Dhotswan.only` emptied, whose edit was withheld and still has to be sent.
   */
  @Test fun `the already-delivered wording is chosen on the thinned gather, not the only-filtered one`() {
    val code = codeOf(hotReloadTaskSource())
    val at = code.indexOf("HotReloadMarkers.noClassesAlreadyDelivered(")
    assertTrue("the already-delivered no-classes line has no call site", at > 0)
    val guard = code.substring(maxOf(0, at - 220), at)
    assertTrue(
      "must require the already-delivered filters to have dropped something. Guard:\n$guard",
      guard.contains("alreadyDelivered > 0"),
    )
    assertTrue(
      "must require the already-delivered-THINNED gather to be empty (not `classFiles`, which `-Dhotswan.only` " +
        "can empty on its own). Guard:\n$guard",
      guard.contains("allClassFilesThinned.isEmpty()"),
    )
  }

  /**
   * The device's restart demand must fail the build, not merely be printed.
   *
   * The IDE only routes a restart when the Gradle invocation exits non-zero
   * (`HotReloadService`: `routeRestartRequired(if (exit != 0) why else null, ...)`), so a demand that is
   * logged instead of thrown never relaunches the app. A source pin, because the throw lives inside the
   * task action, which no unit test can drive.
   */
  @Test fun `the device's restart demand is thrown, and only when one was actually made`() {
    val code = codeOf(hotReloadTaskSource())
    val at = code.indexOf("throw GradleException(restartRequiredFromConfirm(")
    assertTrue(
      "the confirm-side restart demand must be raised as a GradleException (exit != 0), or the IDE " +
        "never restarts the app. No `throw GradleException(restartRequiredFromConfirm(` found.",
      at > 0,
    )
    val guard = code.substring(maxOf(0, at - 220), at)
    assertTrue(
      "it must fire only when the device actually demanded one — an unconditional throw would fail " +
        "every healthy reload. Guard:\n$guard",
      guard.contains("restartReason.isNotBlank()"),
    )
    // Guard the guard: the builder must exist and carry the frozen head, or the pin passes vacuously.
    assertTrue(
      "restartRequiredFromConfirm must build the RESTART_REQUIRED line",
      code.contains("fun restartRequiredFromConfirm(") &&
        code.contains("hotReload: server replied RESTART_REQUIRED"),
    )
  }

  @Test fun `unrecognized-response marker keeps its prefix and echoes the body`() {
    assertEquals(
      "hotReload: unrecognized server response: {\"status\":\"from_the_future\"}",
      HotReloadMarkers.unrecognizedResponse("{\"status\":\"from_the_future\"}"),
    )
  }

  // ── (1a-bis) the device-verdict line ─────────────────────────────────────────────────────
  //
  // The line reports the device's own counters after the round-trip, never the client's request
  // (`HotReloadTask.groupKeys` defaults to `"none"`, so the request's key list is empty on an ordinary
  // push). These tests pin that it reports the device's numbers, says UNKNOWN instead of guessing when
  // the app did not send them, and keeps "nothing was reported" distinct from "the app found nothing".

  @Test fun `device verdict reports the app's own counters, not the client's empty request`() {
    // A body-only literal edit: the client sent 0 group keys and the app answered "1 structural,
    // 10 body-only, 0 remember re-inits".
    val line = HotReloadMarkers.deviceVerdict(
      structuralKeys = 1,
      bodyChangedKeys = 10,
      rememberReinits = 0,
      keylessBodyChanges = 0,
      staticInitChanges = 0,
    )
    assertTrue("the app's structural count must survive to the user: $line", line.contains("1 structural"))
    assertTrue(line.contains("10 body-only"))
    assertTrue("zero re-inits is the honest state signal: $line", line.contains("NO remember{} slot re-initialised"))
    // A property of the reload's effect cannot be claimed from an empty request field, so the line may
    // never use that phrasing.
    assertFalse("must not re-assert the unbackable claim: $line", line.contains("state-preserving"))
  }

  /**
   * When the app rebuilds re-nested groups (for example after unwrapping a lazy item), every remember{}
   * inside them is re-created, and the reply's `invalidation` is `"rebuild"`. The line must not then say
   * that no remember{} slot was re-initialised.
   */
  @Test fun `device verdict never says no remember slot was lost when the app rebuilt re-nested groups`() {
    val keyed = HotReloadMarkers.deviceVerdict(1, 22, 0, 0, 0, invalidation = "rebuild")
    assertFalse(keyed, keyed.contains("NO remember{} slot"))
    assertTrue(keyed, keyed.contains("every remember{} inside them was re-created"))
    val withReinits = HotReloadMarkers.deviceVerdict(1, 2, 2, 0, 0, invalidation = "rebuild")
    assertTrue(withReinits, withReinits.contains("2 remember{} slot(s) re-initialised, and the app rebuilt"))
    val keyless = HotReloadMarkers.deviceVerdict(0, 0, 0, 0, 0, invalidation = "rebuild")
    assertFalse(keyless, keyless.contains("nothing on screen can have changed"))
    assertTrue(keyless, keyless.contains("re-created") && keyless.contains("the screen can have changed"))
    // Every other route keeps its sentences byte for byte, except the all-zero code-token reload (next test).
    for (route in listOf("code-tokens", "whole-tree", "")) {
      assertTrue(route, HotReloadMarkers.deviceVerdict(1, 22, 0, 0, 0, route).endsWith("and NO remember{} slot re-initialised"))
    }
    for (route in listOf("whole-tree", "")) {
      assertTrue(route, HotReloadMarkers.deviceVerdict(0, 0, 0, 0, 0, route).endsWith("so nothing on screen can have changed"))
    }
  }

  /**
   * A literal edited inside a lazy `item {}` header can change the screen while every counter is zero. The
   * app takes the code-token route only when the push changed some method's code (`no-changed-code` sends
   * it to the whole tree otherwise), so that route must never be reported as "nothing can have changed".
   */
  @Test fun `an all-zero code-token reload says the code changed, never that nothing can have`() {
    val line = HotReloadMarkers.deviceVerdict(0, 0, 0, 0, 0, invalidation = "code-tokens")
    assertFalse(line, line.contains("nothing on screen can have changed"))
    assertTrue(line, line.contains("method code that changed") && line.contains("the screen can have changed"))
    // The routing-distribution script buckets the keyless family by this head (reinit 0, as on the wire).
    assertTrue(line, line.contains("NO @Composable key changed, but the app DID find"))
  }

  @Test fun `device verdict names re-initialised remember slots — the only deliberate state loss`() {
    val line = HotReloadMarkers.deviceVerdict(
      structuralKeys = 0,
      bodyChangedKeys = 6,
      rememberReinits = 5,
      keylessBodyChanges = 0,
      staticInitChanges = 0,
    )
    assertTrue(line.contains("5 remember{} slot(s) re-initialised"))
    assertFalse(line.contains("NO remember{}"))
  }

  @Test fun `an app runtime that does not report the verdict yields UNKNOWN, never a guess`() {
    // `-1` is what `extractJsonInt` yields for an `Ok` from a runtime that does not report the field. A
    // wrong "state-preserving" and a wrong "structural" are equally bad, so neither may be invented.
    for (v in listOf(
      HotReloadMarkers.deviceVerdict(-1, -1, -1, -1, -1),
      // ...and a `-1` among the key counters wins even when the unkeyed pair is fully reported: the
      // key half is what the sentence is about, so a partial runtime may not be read as a clean one.
      HotReloadMarkers.deviceVerdict(2, 3, -1, 0, 0),
      HotReloadMarkers.deviceVerdict(-1, 0, 0, 0, 0),
    )) {
      assertTrue("must say UNKNOWN: $v", v.contains("UNKNOWN"))
      assertFalse(v.contains("state-preserving"))
      assertFalse("a missing verdict must not read as 'the app found nothing': $v", v.contains("found NO"))
    }
  }

  @Test fun `all-zero is the silent-stale signal and is distinct from not-reported`() {
    // All five zero: the only shape licensed to say "nothing changed". The two unkeyed counters are
    // what the claim rests on, reported here as 0 ("the app looked and found none"). The `-1` (not
    // reported) shape is pinned separately, below.
    val nothingChanged = HotReloadMarkers.deviceVerdict(0, 0, 0, 0, 0)
    assertTrue("the app looked and found nothing — that is a real finding: $nothingChanged", nothingChanged.contains("found NO @Composable body"))
    // ...and it must say what backs the finding: the three key counters cannot see a keyless body or a
    // `<clinit>`, so the claim names the two counters that can.
    assertTrue("the claim must name what backs it: $nothingChanged", nothingChanged.contains("no keyless body"))
    assertTrue(nothingChanged.contains("no changed static initializer"))
    assertFalse(nothingChanged.contains("UNKNOWN"))
    assertFalse(
      "0 must never be confused with -1",
      nothingChanged == HotReloadMarkers.deviceVerdict(-1, -1, -1, -1, -1),
    )
  }

  // ── (1a-ter) the unkeyed counters ───────────────────────────────────────────────────────────
  //
  // `keylessBodyChangedClasses` (a `lambda$N$M` composable-lambda helper or an inner lambda's `invoke`;
  // Compose >= 1.9 emits no `@FunctionKeyMeta` for either) and `staticInitChangedClasses` (a top-level
  // `val PrimaryColor = Color(0x...)`) are changes the three key counters cannot see. The runtime acts on
  // them with whole-tree invalidation, so when all key counters are 0 the line must still report them
  // rather than claim nothing on screen can have changed.

  @Test fun `a keyless-body-only reload does not report that nothing changed`() {
    // The canonical case: the edited literal lives in a `Screen$lambda$4$0` helper, which carries no
    // key, so every keyed counter is 0.
    val line = HotReloadMarkers.deviceVerdict(0, 0, 0, keylessBodyChanges = 2, staticInitChanges = 0)
    assertFalse(
      "a keyless-body change must never be reported as 'nothing changed': $line",
      line.contains("nothing on screen can have changed"),
    )
    assertTrue("the count must reach the user: $line", line.contains("2 class(es) whose KEYLESS body changed"))
    assertTrue(
      "and what the app did about it, since that is why the edit still lands: $line",
      line.contains("recomposed the whole tree"),
    )
    // The runtime logs the same caveat: Compose 1.9+ identity-caches the `ComposableLambdaImpl`, so the
    // flush can take one interaction. Reporting the change without it would make a wrong promise.
    assertTrue("the interaction caveat belongs to the keyless half: $line", line.contains("one interaction"))
    assertFalse("still not a state claim", line.contains("state-preserving"))
  }

  @Test fun `a keyless-body reload the app ran on code tokens says so, without the whole-tree claim`() {
    // `Ok.invalidation` = "code-tokens": only the scopes that ran the edited bodies were re-run, so the
    // whole-tree sentence and its lambda-identity caveat would both be false.
    val line = HotReloadMarkers.deviceVerdict(0, 0, 0, keylessBodyChanges = 2, staticInitChanges = 0, invalidation = "code-tokens")
    assertTrue("the count still reaches the user: $line", line.contains("2 class(es) whose KEYLESS body changed"))
    assertTrue(line, line.contains("re-ran the scopes that executed them"))
    assertFalse(line, line.contains("recomposed the whole tree"))
    assertFalse(line, line.contains("one interaction"))
    // A runtime without the field reports nothing, and it always runs the whole-tree pass.
    assertTrue(HotReloadMarkers.deviceVerdict(0, 0, 0, 2, 0, invalidation = "").contains("recomposed the whole tree"))
  }

  @Test fun `a clinit-only reload is named too, and is not given the keyless caveat`() {
    // A top-level `val PrimaryColor = Color(0x...)` edit leaves every @Composable body byte-identical,
    // so this shape is all-zero-keys as well, and it is the common theme-token edit. The runtime answers
    // it with `invalidateAllRestartScopes`, not the keyless flush, so the lambda-cache caveat is false here.
    val line = HotReloadMarkers.deviceVerdict(0, 0, 0, keylessBodyChanges = 0, staticInitChanges = 1)
    assertFalse("must not claim nothing changed: $line", line.contains("nothing on screen can have changed"))
    assertTrue(line.contains("1 class(es) whose static initializer this swap flagged as changed"))
    assertFalse("the keyless caveat must not leak onto a clinit-only line: $line", line.contains("one interaction"))
    // The wording is the contract. The runtime's set lumps a real `<clinit>` edit together with a
    // first-push shadow-register and keeps no discriminator that reaches this frame, so the line may only
    // say "this swap flagged as changed". Claiming the user edited an initializer would be a false alarm
    // on every first push (see `HotSwanV2Server.isPinnedObjectWithEditedInitializer`).
    assertFalse("must not accuse the user of an edit it cannot see: $line", line.contains("you edited"))
    assertFalse(line.contains("your edit"))
  }

  @Test fun `both unkeyed findings are named in one line when both fire`() {
    val line = HotReloadMarkers.deviceVerdict(0, 0, 0, keylessBodyChanges = 2, staticInitChanges = 3)
    assertTrue(line.contains("2 class(es) whose KEYLESS body changed"))
    assertTrue(line.contains("3 class(es) whose static initializer this swap flagged as changed"))
    assertTrue("the two findings must be joined, not one overwriting the other: $line", line.contains(" and "))
    assertFalse(line.contains("nothing on screen can have changed"))
  }

  @Test fun `an app runtime that reports the key counters but not the unkeyed ones says UNKNOWN`() {
    // A runtime that reports the key counters but not the two unkeyed ones answers `-1` for them
    // (`HotReloadTask`'s `?: -1`). Reading that as "the app found no keyless change" would be a false
    // clean bill.
    val line = HotReloadMarkers.deviceVerdict(0, 0, 0, keylessBodyChanges = -1, staticInitChanges = -1)
    assertTrue("an unreported half is UNKNOWN, never a clean bill: $line", line.contains("UNKNOWN"))
    assertFalse("and must NOT be the silent-stale sentence: $line", line.contains("nothing on screen can have changed"))
    assertNotEquals(
      "-1 must not render as 0",
      HotReloadMarkers.deviceVerdict(0, 0, 0, 0, 0),
      line,
    )
    // ...and it is still a different line from "this runtime reported no verdict at all", because the
    // key half was reported and was zero.
    assertNotEquals(HotReloadMarkers.deviceVerdict(-1, -1, -1, -1, -1), line)
  }

  @Test fun `a positive unkeyed finding outranks an unreported sibling counter`() {
    // Mixed shapes cannot occur today (both counters ship in one `Ok`), so this pins the rule rather
    // than a live case: a fact about this reload must beat a missing field.
    val line = HotReloadMarkers.deviceVerdict(0, 0, 0, keylessBodyChanges = 1, staticInitChanges = -1)
    assertTrue(line.contains("1 class(es) whose KEYLESS body changed"))
    assertFalse("a positive finding is not an UNKNOWN: $line", line.contains("UNKNOWN"))
    // The unreported sibling is simply not mentioned, never rendered as `-1 class(es)`.
    assertFalse("a -1 must never be printed as a count: $line", line.contains("-1 class(es)"))
  }

  @Test fun `a keyed reload appends the unkeyed finding and degrades to the old line without it`() {
    val withUnkeyed = HotReloadMarkers.deviceVerdict(1, 10, 0, keylessBodyChanges = 2, staticInitChanges = 0)
    val plain = HotReloadMarkers.deviceVerdict(1, 10, 0, keylessBodyChanges = 0, staticInitChanges = 0)
    assertTrue("the counts stay first — the IDE truncates the END of the line: $withUnkeyed", withUnkeyed.startsWith(plain))
    assertTrue(withUnkeyed.contains(", plus 2 class(es) whose KEYLESS body changed"))
    // A runtime that does not report the unkeyed counters gets the plain keyed line. The keyed head
    // already says something changed, so an unknown unkeyed half cannot make it false; silence is
    // correct here, and only here.
    assertEquals(
      "an old runtime must get the plain keyed sentence, unchanged",
      plain,
      HotReloadMarkers.deviceVerdict(1, 10, 0, keylessBodyChanges = -1, staticInitChanges = -1),
    )
  }

  @Test fun `the device verdict never perturbs the applied-count regex`() {
    // The IDE's success parse is `hotReload: applied[^\n]*?reloadedCount=(\d+)` over the whole combined
    // stdout. Every shape of these lines is checked against every head the IDE anchors on, and against
    // `reloadedCount=` on its own, so none can add a phantom leg or change a multi-leg reload's count.
    val shapes = listOf(
      HotReloadMarkers.deviceVerdict(1, 10, 0, 0, 0),
      HotReloadMarkers.deviceVerdict(0, 6, 5, 0, 0),
      HotReloadMarkers.deviceVerdict(0, 0, 0, 0, 0),
      HotReloadMarkers.deviceVerdict(-1, -1, -1, -1, -1),
      // The unkeyed-counter shapes carry the most prose, so they are held to the same rule.
      HotReloadMarkers.deviceVerdict(0, 0, 0, 2, 0),
      HotReloadMarkers.deviceVerdict(0, 0, 0, 0, 1),
      HotReloadMarkers.deviceVerdict(0, 0, 0, -1, -1),
      HotReloadMarkers.deviceVerdict(1, 10, 0, 2, 1),
      // These two print counts too, and `reconciled` deliberately sits outside the outcome heads: it
      // must change no outcome and no leg count.
      HotReloadMarkers.readTimeout("127.0.0.1", 8640, 8601, "", true, 60_000, false),
      HotReloadMarkers.reconciled(listOf("com/x/AKt.ForYouScreen", "com/x/AKt.TopicSelection")),
    )
    val heads = listOf(
      "hotReload: applied",
      "hotReload: nothing-applied",
      "hotReload: partial",
      "hotReload: no-classes",
      "hotReload: unrecognized",
      "hotReload: markers=",
      "reloadedCount=",
    )
    for (line in shapes) {
      for (head in heads) {
        assertFalse("the verdict line must not look like `$head`: $line", line.contains(head))
      }
    }
    val stdout = HotReloadMarkers.applied(3, HotReloadMarkers.LEG_ANDROID) + "\n" + shapes.joinToString("\n") + "\n"
    val counts = Regex("""hotReload: applied[^\n]*?reloadedCount=(\d+)""").findAll(stdout)
      .map { it.groupValues[1] }.toList()
    assertEquals("exactly one applied count, from the applied marker only", listOf("3"), counts)
  }

  @Test fun `every marker is single-line and in the hotReload family`() {
    // The IDE regexes are line-scoped (`[^\n]+`): a marker that wrapped would be truncated, and one
    // that lost the `hotReload: ` family prefix would never be found at all.
    val all = listOf(
      HotReloadMarkers.CAPABILITY,
      HotReloadMarkers.applied(0, HotReloadMarkers.LEG_ANDROID),
      HotReloadMarkers.nothingApplied(listOf("A"), "m"),
      HotReloadMarkers.partial("m"),
      HotReloadMarkers.noClasses("/d"),
      HotReloadMarkers.noClassesUnreadable(1),
      HotReloadMarkers.unrecognizedResponse("{}"),
      HotReloadMarkers.deviceVerdict(1, 10, 0, 0, 0),
      HotReloadMarkers.deviceVerdict(0, 0, 0, 0, 0),
      HotReloadMarkers.deviceVerdict(-1, -1, -1, -1, -1),
      HotReloadMarkers.deviceVerdict(0, 0, 0, 2, 1),
      HotReloadMarkers.deviceVerdict(0, 0, 0, -1, -1),
      // The two client-side delivery lines follow the same rules.
      HotReloadMarkers.delivering(
        buildDeliveryLedger(listOf(ClassOrigin("a/AKt", "A.kt")), emptyList(), 57),
      ),
      HotReloadMarkers.withheld(listOf(WithheldSource("A.kt", 2, WithheldReasons.BY_ONLY))),
      // The read-timeout remedy and the reconciliation notice follow the same rules.
      HotReloadMarkers.readTimeout("127.0.0.1", 8640, 8601, "", true, 60_000, false),
      HotReloadMarkers.readTimeout("127.0.0.1", 8621, 8621, "", false, 60_000, true),
      HotReloadMarkers.reconciled(listOf("com/x/AKt.ForYouScreen")),
      // The silent-heartbeat refusal and the closed connection, both legs.
      HotReloadMarkers.appUnresponsive("127.0.0.1", 8640, 8601, "", true, 10_000),
      HotReloadMarkers.appUnresponsive("127.0.0.1", 8621, 8621, "", false, 10_000),
      HotReloadMarkers.connectionClosed("127.0.0.1", 8640, 8601, true),
      HotReloadMarkers.connectionClosed("127.0.0.1", 8621, 8621, false),
      HotReloadMarkers.versionMismatch("2.1.0", "2.2.0", "com.example.app", "127.0.0.1", 8601, useAdb = true),
      HotReloadMarkers.versionMismatch("", "2.2.0", null, "127.0.0.1", 8621, useAdb = false),
    )
    for (line in all) {
      assertTrue("must start with the family prefix: $line", line.startsWith("hotReload: "))
      assertFalse("must be a single line: $line", line.contains('\n'))
    }
  }

  @Test fun `a closed or silent android connection names the device port, not only the forward's`() {
    for (line in listOf(
      HotReloadMarkers.connectionClosed("127.0.0.1", 8640, 8601, true),
      HotReloadMarkers.appUnresponsive("127.0.0.1", 8640, 8601, "", true, 10_000),
    )) {
      assertTrue("names the device port: $line", line.contains("device port 8601"))
    }
  }

  @Test fun `the delivering and withheld lines never perturb the applied-count regex either`() {
    // Same obligation as the device-verdict line: `delivering` prints class counts next to a marker
    // family the IDE scans with `hotReload: applied[^\n]*?reloadedCount=(\d+)` over the whole combined
    // stdout. A shape that happened to contain one of those anchors would add a phantom leg.
    val shapes = listOf(
      HotReloadMarkers.delivering(
        buildDeliveryLedger(listOf(ClassOrigin("a/AKt", "A.kt")), emptyList(), 57),
      ),
      HotReloadMarkers.delivering(
        buildDeliveryLedger((1..20).map { ClassOrigin("a/F$it", "F$it.kt") }, emptyList(), 0),
      ),
      HotReloadMarkers.delivering(buildDeliveryLedger(listOf(ClassOrigin("a/X", null)), emptyList(), 0)),
      HotReloadMarkers.withheld(
        listOf(
          WithheldSource("A.kt", 2, WithheldReasons.BY_ONLY),
          WithheldSource("B.kt", 1, WithheldReasons.UNREADABLE),
          WithheldSource("C.kt", 1, WithheldReasons.SHADOWED),
        ),
      ),
    )
    val heads = listOf(
      "hotReload: applied",
      "hotReload: nothing-applied",
      "hotReload: partial",
      "hotReload: no-classes",
      "hotReload: unrecognized",
      "hotReload: markers=",
      "reloadedCount=",
    )
    for (line in shapes) {
      for (head in heads) {
        assertFalse("the delivering/withheld line must not look like `$head`: $line", line.contains(head))
      }
    }
    val stdout = HotReloadMarkers.applied(3, HotReloadMarkers.LEG_ANDROID) + "\n" + shapes.joinToString("\n") + "\n"
    val counts = Regex("""hotReload: applied[^\n]*?reloadedCount=(\d+)""").findAll(stdout)
      .map { it.groupValues[1] }.toList()
    assertEquals("exactly one applied count, from the applied marker only", listOf("3"), counts)
  }

  // ── (1b) level contract ──────────────────────────────────────────────────────────────────

  @Test fun `WARN is below QUIET, which is why -q drops warn-level markers`() {
    // Stated against the real Gradle enum: `-q` raises the threshold to QUIET, so every level below it
    // (including WARN) is filtered out of stdout.
    assertTrue(
      "Gradle order is DEBUG < INFO < LIFECYCLE < WARN < QUIET < ERROR",
      LogLevel.WARN.ordinal < LogLevel.QUIET.ordinal,
    )
    assertTrue(LogLevel.LIFECYCLE.ordinal < LogLevel.QUIET.ordinal)
    assertTrue(LogLevel.INFO.ordinal < LogLevel.QUIET.ordinal)
    // ...and ERROR survives, which is why a thrown GradleException always reaches the IDE.
    assertTrue(LogLevel.QUIET.ordinal < LogLevel.ERROR.ordinal)
  }

  @Test fun `no outcome marker is emitted at logger-warn`() {
    val code = codeOf(hotReloadTaskSource())
    for (window in callWindows(code, "logger.warn(")) {
      for (banned in OUTCOME_MARKER_TOKENS) {
        assertFalse(
          "an outcome marker must never be logged at `warn` — `-q` drops it and the IDE " +
            "reports a false green. Offending `logger.warn(` call:\n$window",
          window.contains(banned),
        )
      }
    }
  }

  @Test fun `every outcome marker is emitted at logger-quiet or thrown`() {
    val code = codeOf(hotReloadTaskSource())
    var emissions = 0
    var idx = code.indexOf(MARKER_QUALIFIER)
    while (idx >= 0) {
      emissions++
      val lead = code.substring(maxOf(0, idx - 160), idx)
      assertTrue(
        "a HotReloadMarkers value must be emitted at `logger.quiet` (survives `-q`) or thrown " +
          "as a GradleException (exit != 0). Offending context:\n$lead$MARKER_QUALIFIER",
        lead.contains("logger.quiet(") || lead.contains("GradleException("),
      )
      idx = code.indexOf(MARKER_QUALIFIER, idx + MARKER_QUALIFIER.length)
    }
    // Guard the guard: if the call sites are ever renamed away, this test must not silently pass.
    // (7 outcome builders plus the [HotReloadMarkers.CAPABILITY] handshake: at least 8 references.)
    assertTrue("expected every marker builder to have a call site, found $emissions", emissions >= 8)
  }

  /**
   * The refusal says nothing was sent, which holds only while it is thrown before the push builds its payload: after
   * the wrong-app gate (a foreign app is the more accurate verdict) and before the THIN stage. A source pin for the
   * same reason as the restart demand above: the throw lives inside the task action.
   */
  @Test fun `the version refusal is thrown after the wrong-app gate and before the payload exists`() {
    val code = codeOf(hotReloadTaskSource())
    val wrongApp = code.indexOf("HotReloadMarkers.wrongApp(")
    val refusal = code.indexOf("mismatchedHotswanVersion(compilerPluginVersion.get(), identity)")
    val thin = code.indexOf("marks.enter(ReloadStage.THIN)")
    assertTrue("all three anchors must exist: $wrongApp $refusal $thin", wrongApp > 0 && refusal > 0 && thin > 0)
    assertTrue("order must be wrong-app < version < THIN: $wrongApp $refusal $thin", wrongApp < refusal && refusal < thin)
    val thrown = code.substring(refusal, refusal + 300)
    assertTrue(
      "the refusal must be thrown, or the IDE paints the save green: $thrown",
      thrown.contains("throw GradleException(") && thrown.contains("HotReloadMarkers.versionMismatch("),
    )
    assertTrue(
      "the only condition on the refusal is its switch",
      code.substring(refusal - 60, refusal).trimEnd().endsWith("if (hotswanVersionGuard()) {"),
    )
  }

  @Test fun `the version refusal is on unless switched off`() {
    val key = "hotswan.versionGuard"
    val saved = System.getProperty(key)
    try {
      System.clearProperty(key)
      assertTrue("default on", hotswanVersionGuard())
      System.setProperty(key, "false")
      assertFalse(hotswanVersionGuard())
      System.setProperty(key, "true")
      assertTrue(hotswanVersionGuard())
    } finally {
      if (saved == null) System.clearProperty(key) else System.setProperty(key, saved)
    }
  }

  @Test fun `the version refusal names the app and both HotSwans, says nothing was sent, and the remedy`() {
    val named = HotReloadMarkers.versionMismatch("2.1.0", "2.2.0", "com.example.app", "127.0.0.1", 8601, useAdb = true)
    // The port the app listens on, which the user can check on the device; never the forward's host end.
    assertTrue(named, named.contains("`com.example.app` (device port 8601) was built with HotSwan 2.1.0"))
    assertTrue(named, named.contains("compiles with HotSwan 2.2.0") && named.contains("nothing was sent"))
    // An install alone does not start the app, and the next save would then fail to connect.
    assertTrue(named, named.contains("Run the app once") && named.contains("and start it"))
    assertTrue(named, named.contains("still reports 2.1.0") && named.contains("`interpreter-runtime` to that version"))
    // Desktop: no app name, no adb, no Android install task, and its own runtime artifact.
    val desktop = HotReloadMarkers.versionMismatch("", "2.2.0", null, "127.0.0.1", 8621, useAdb = false)
    assertTrue(desktop, desktop.contains("The app at 127.0.0.1:8621 was built with a HotSwan older than this one"))
    assertTrue(desktop, desktop.contains("Start the desktop app again") && !desktop.contains("install<Variant>"))
    assertTrue(desktop, desktop.contains("still reports no version") && desktop.contains("`interpreter-runtime-core`"))
  }

  @Test fun `marker literals live only in the HotReloadMarkers object`() {
    // One greppable home, so a call site cannot introduce an ad-hoc `logger.warn("hotReload: ...")` that
    // bypasses the level contract.
    val code = codeOf(hotReloadTaskSource())
    val objectStart = code.indexOf("internal object HotReloadMarkers")
    assertTrue("HotReloadMarkers object not found", objectStart > 0)
    val objectEnd = code.indexOf("\n}", objectStart)
    assertTrue("HotReloadMarkers object end not found", objectEnd > objectStart)
    for (token in OUTCOME_MARKER_TOKENS.filter { it != MARKER_QUALIFIER }) {
      var at = code.indexOf(token)
      while (at >= 0) {
        assertTrue(
          "marker literal `$token` must only be constructed inside HotReloadMarkers",
          at in objectStart..objectEnd,
        )
        at = code.indexOf(token, at + token.length)
      }
    }
  }

  // ── (1c) the capability handshake ──────────────────────────────────────────────────────────

  /**
   * A frozen wire contract. The IDE matches this line verbatim to decide whether it may apply its strict
   * "exit 0 and no outcome marker means failure" rule. The Gradle plugin is pinned per project while the
   * IDE plugin updates independently, so both skew directions must stay safe: an IDE talking to a plugin
   * without the handshake stays lenient, and one that sees it goes strict. Re-spelling the token
   * (including bumping `1` to `2`) would make this plugin look pre-handshake to released IDE builds; a
   * future capability bump adds a new token line and leaves this one byte-identical.
   */
  @Test fun `the capability handshake line is frozen at hotReload markers=1`() {
    assertEquals("hotReload: markers=1", HotReloadMarkers.CAPABILITY)
  }

  /**
   * The handshake must be unconditional: if an early `return` or `throw` could pre-empt it, the IDE could
   * not tell "old plugin, be lenient" from "new plugin that bailed early". Pinned structurally: the
   * emission must be the first statement of the task action, so no gate can be inserted above it.
   */
  @Test fun `the capability handshake is emitted at quiet before every early exit in push`() {
    val code = codeOf(hotReloadTaskSource())
    val pushAt = code.indexOf("internal fun push() {")
    assertTrue("the @TaskAction `push()` was not found — did it get renamed?", pushAt > 0)
    val emitAt = code.indexOf("logger.quiet(HotReloadMarkers.CAPABILITY)", pushAt)
    assertTrue(
      "the capability handshake must be emitted from inside push() at `logger.quiet` (the only " +
        "level that survives the IDE's `-q`)",
      emitAt > pushAt,
    )
    val prologue = code.substring(pushAt + "internal fun push() {".length, emitAt)
    for (exit in listOf("return", "throw ")) {
      assertFalse(
        "nothing may exit push() before the capability handshake — a conditional handshake makes " +
          "\"old plugin\" and \"new plugin that bailed early\" indistinguishable to the IDE, which is " +
          "the whole false-red/false-green ambiguity this token removes. Offending prologue:\n" +
          prologue,
        prologue.contains(exit),
      )
    }
  }

  // ── (2) the remedy sentence must match the leg's actual transport ─────────────────────────

  @Test fun `connect failure on the android leg still prescribes adb forward`() {
    // The android leg dials the reserved host-side forward port (8640+, `androidLocalForwardPort`), not
    // the device port, so the remedy must spell the exact forward the task issued; a same-port forward
    // would collide with an iOS simulator on host 8601.
    val msg = HotReloadMarkers.connectFailure(
      host = "127.0.0.1",
      localPort = 8640,
      devicePort = 8601,
      serial = "",
      useAdb = true,
      causeType = "ConnectException",
      causeMessage = "Connection refused",
    )
    assertEquals(
      "hotReload: failed to talk to HotSwanV2Server at 127.0.0.1:8640 — is the app running and " +
        "is `adb forward tcp:8640 tcp:8601` active? (ConnectException: Connection refused)",
      msg,
    )
  }

  /**
   * The remedy must carry the `-s <serial>` the task itself passes.
   *
   * The IDE always names the device (`ANDROID_SERIAL`), so [adbForwardArgv] issues
   * `adb -s <serial> forward ...`. Printed without it, a user with two devices attached who copy-pastes
   * the line would rebind the forward to the wrong device. The no-serial spelling above is unchanged.
   */
  @Test fun `connect failure names the device when the task named one`() {
    val msg = HotReloadMarkers.connectFailure(
      host = "127.0.0.1",
      localPort = 8640,
      devicePort = 8601,
      serial = "emulator-5554",
      useAdb = true,
      causeType = "ConnectException",
      causeMessage = "Connection refused",
    )
    assertTrue("must quote the forward the task actually issued: $msg", msg.contains("`adb -s emulator-5554 forward tcp:8640 tcp:8601`"))
    // ...and the quoted text is the argv, so the two cannot drift.
    assertEquals(
      adbForwardArgv("emulator-5554", 8640, 8601).joinToString(" "),
      adbForwardCommand("emulator-5554", 8640, 8601),
    )
  }

  @Test fun `connect failure on the desktop leg never mentions adb`() {
    val msg = HotReloadMarkers.connectFailure(
      host = "127.0.0.1",
      localPort = 8621,
      devicePort = 8621,
      serial = "",
      useAdb = false,
      causeType = "ConnectException",
      causeMessage = "Connection refused",
    )
    // A desktop-only user may not have the Android SDK installed, so prescribing `adb` is a dead end.
    // The remedy must name the desktop app and the port it has to be holding.
    assertFalse("desktop remedy must not mention adb: $msg", msg.contains("adb"))
    assertTrue(msg.contains("desktop app"))
    assertTrue(msg.contains("8621"))
    assertTrue(msg.startsWith("hotReload: failed to talk to HotSwanV2Server at 127.0.0.1:8621 — "))
    assertTrue(msg.endsWith("(ConnectException: Connection refused)"))
  }

  @Test fun `closed-connection message on the android leg still prescribes adb logcat`() {
    val msg = HotReloadMarkers.connectionClosed("127.0.0.1", 8640, 8601, useAdb = true)
    assertEquals(
      "hotReload: connected to 127.0.0.1:8640 (forwarded to device port 8601) but the app closed the " +
        "connection without replying — is the app actually running (not mid-restart / crashed)? " +
        "Check `adb logcat | grep HotSwanV2`.",
      msg,
    )
  }

  @Test fun `closed-connection message on the desktop leg never mentions adb`() {
    val msg = HotReloadMarkers.connectionClosed("127.0.0.1", 8621, 8621, useAdb = false)
    assertFalse("desktop remedy must not mention adb: $msg", msg.contains("adb"))
    assertTrue(msg.contains("desktop app"))
    assertTrue(msg.startsWith("hotReload: connected to 127.0.0.1:8621 "))
  }

  // ── helpers ──────────────────────────────────────────────────────────────────────────────

  private companion object {
    const val MARKER_QUALIFIER = "HotReloadMarkers."

    /**
     * `ReloadLegPlan.HOT_RELOAD_LEG_TAG`, replicated. `:plugin` and `:interpreter-compiler-gradle` do not
     * depend on each other, so the two ends of the tag are independent literals and this copy is the only
     * mechanical link, like the `reloadedCount=(\d+)` copies above.
     */
    val IDE_LEG_TAG: Regex = Regex("""(?<![^\s])leg=(\S*)""")

    /** The builder whose line must stay closed, and its single call site. */
    const val APPLIED_SIGNATURE = "fun applied("
    const val APPLIED_CALL = "HotReloadMarkers.applied("

    /**
     * `HotReloadOutcomeMarkers.APPLIED_HEAD`, replicated. Everything the IDE leg-parses is selected by
     * `startsWith` on this, so it names the set of lines the closed-line contract has to cover, which is
     * why clause (e) requires the set to have exactly one member.
     */
    const val APPLIED_HEAD_LITERAL = "hotReload: applied"

    /**
     * Types whose `toString()` is a bounded machine token: digits, or `true`/`false`. None can contain
     * whitespace, a `leg=` or a `reloadedCount=`, which is the property the closed-line pin needs.
     * `String`, `CharSequence`, `List<String>`, `File` and `Provider<...>` are deliberately not here.
     */
    val MACHINE_TOKEN_TYPES = setOf("Int", "Long", "Boolean")

    /** The only admissible provenance for a text-typed argument of [APPLIED_CALL]: the total helper. */
    val LEG_ARGUMENT = Regex("""(?:HotReloadMarkers\.)?legTag\([^()]*\)""")

    /** Lead-ins that end a member declaration, so [memberSource] stops at the next one. */
    val MEMBER_STARTS = listOf("fun ", "val ", "var ", "const ", "private ", "internal ", "@", "}")

    /**
     * The outcome-signal literals (plus the qualifier that produces them). `hotReload: no .class files`
     * is the un-prefixed wording of the empty-gather outcome, listed so it can never be emitted at `warn`.
     * Deliberately excludes the unreadable-`.class` skip and the stale cross-module class fail-safe:
     * those are genuine warnings, not IDE outcome signals, and stay at `logger.warn`.
     */
    val OUTCOME_MARKER_TOKENS = listOf(
      "hotReload: nothing-applied",
      "hotReload: partial —",
      "hotReload: applied —",
      "hotReload: no-classes",
      "hotReload: no .class files",
      "hotReload: unrecognized",
      // Not an outcome (it is the device's verdict on what the reload changed), but it obeys the same
      // two rules: at `warn` the IDE's `-q` would drop it.
      "hotReload: device-verdict",
      // The post-settle verdict, the only line in the family that describes the screen rather than
      // the payload. At `warn` the IDE's `-q` would drop it and a reload whose composition threw would
      // report a clean green.
      "hotReload: not-rendered",
      // The capability handshake. Not an outcome, but at `warn` the IDE's `-q` would drop it, the IDE
      // would conclude "pre-handshake plugin", and the strict no-marker rule would silently stay off.
      "hotReload: markers=",
      MARKER_QUALIFIER,
    )

    private const val TASK_SOURCE_REL =
      "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotReloadTask.kt"

    /**
     * `HotReloadTask.kt` on disk. Gradle runs tests with `workingDir` set to the project dir, but an IDE
     * runner may use the repo root, so walk up trying both layouts. Fails hard when not found: a skipped
     * policy check is indistinguishable from a passing one.
     */
    fun hotReloadTaskSource(): File {
      var dir: File? = File(System.getProperty("user.dir")).absoluteFile
      while (dir != null) {
        File(dir, TASK_SOURCE_REL).takeIf { it.isFile }?.let { return it }
        File(dir, "interpreter-compiler-gradle/$TASK_SOURCE_REL").takeIf { it.isFile }?.let { return it }
        dir = dir.parentFile
      }
      fail("HotReloadTask.kt not found from user.dir=${System.getProperty("user.dir")}")
      error("unreachable")
    }

    /**
     * The file's code with comments removed. Comments and KDoc quote the marker text and the word
     * `logger.warn`, so scanning the raw source would report false positives.
     */
    fun codeOf(file: File): String = buildString {
      for (raw in file.readLines()) {
        val trimmed = raw.trimStart()
        if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) continue
        // Trailing `// ...` on a code line, but only when the `//` is outside a string literal
        // (an even number of unescaped quotes precedes it).
        val slash = raw.indexOf("//")
        val line = if (slash > 0 && raw.take(slash).count { it == '"' } % 2 == 0) raw.take(slash) else raw
        append(line).append('\n')
      }
    }

    /**
     * For every `<call>` occurrence in [code], the text from that call up to the next `logger.` call
     * (or EOF): a conservative, self-terminating window over the whole (possibly multi-line) argument
     * list, without balancing parens through string literals.
     */
    fun callWindows(code: String, call: String): List<String> {
      val windows = ArrayList<String>()
      var at = code.indexOf(call)
      while (at >= 0) {
        val after = at + call.length
        val next = code.indexOf("logger.", after)
        windows += code.substring(at, if (next >= 0) next else code.length)
        at = code.indexOf(call, after)
      }
      return windows
    }

    /**
     * One member declaration of [code]: the line carrying [signature] plus its continuation lines, up to
     * the blank line or the next member that ends it. Fails hard when the signature is gone, because a
     * scan that silently matched nothing reads exactly like a passing one.
     */
    fun memberSource(code: String, signature: String): String {
      val lines = code.lines()
      val start = lines.indexOfFirst { it.contains(signature) }
      if (start < 0) {
        fail(
          "`$signature` is gone from HotReloadTask.kt — the pin reading it cannot run, and an " +
            "unrunnable pin is a false green.",
        )
        error("unreachable")
      }
      val member = StringBuilder(lines[start])
      for (i in start + 1 until lines.size) {
        val trimmed = lines[i].trimStart()
        if (trimmed.isEmpty() || MEMBER_STARTS.any { trimmed.startsWith(it) }) break
        member.append('\n').append(lines[i])
      }
      return member.toString()
    }

    /**
     * The comma-separated arguments of a call, given everything after its opening paren, stopping at the
     * paren that closes it. Paren-balanced rather than split on `,`, so a nested call stays one argument;
     * each argument is whitespace-collapsed so a reformat cannot change the answer.
     */
    fun topLevelArgs(afterOpenParen: String): List<String> {
      val args = ArrayList<String>()
      val current = StringBuilder()
      fun flush() = current.toString().replace(Regex("""\s+"""), " ").trim()
      var depth = 0
      for (c in afterOpenParen) {
        when {
          c == '(' -> {
            depth++
            current.append(c)
          }
          c == ')' && depth == 0 -> {
            if (flush().isNotEmpty()) args += flush()
            return args
          }
          c == ',' && depth == 0 -> {
            args += flush()
            current.clear()
          }
          else -> {
            if (c == ')') depth--
            current.append(c)
          }
        }
      }
      return args + flush()
    }
  }
}
