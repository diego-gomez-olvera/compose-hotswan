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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * `ARG_UNSUPPORTED` must name the deepest failing sub-expression, not the parameter.
 *
 * A detail that stops at the argument (``argument `modifier: Modifier` (IrCall) matches no ArgSource
 * classifier``) collapses every distinct failure inside a Modifier chain into one "Modifier" bucket, which
 * reads like one high-yield gap while the occurrences actually resolve to dozens of distinct causes. The
 * exclusion histogram is what ranks the gaps, so a bucket that conflates causes mis-ranks all of them. These
 * tests pin the decomposition on shapes whose real cause is known by construction.
 */
class ProducerArgDeepCauseTest {

  @get:Rule
  public val tmp: TemporaryFolder = TemporaryFolder()

  private val fixture = """
    package demo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.remember

    @Composable fun Text(text: String) {}
    @Composable fun Sink(value: Any?) {}
    fun consume(items: List<String>): String = items.first()
    fun consumeSet(items: Set<String>): String = items.first()

    // (1) VARARG — the failing part is the vararg literal, several frames below the argument. `listOf`
    // converts at op-35 and `setOf` at op-41, so the pin is a SPREAD, the vararg shape
    // with no encoding by design (an unpacked array cannot ride the stack).
    @Composable fun VarargArg(arr: Array<String>) { Sink(consumeSet(setOf(*arr))) }

    // (2) A SUSPEND LAMBDA in an argument — a completely different cause from a vararg, which a coarse label
    //     would report identically. (A plain top-level function would not do here: one with pushable
    //     arguments is exactly what op-13 encodes, so it converts.)
    //     An awaiting body rides op-19 as compiled code, so this one also captures seventeen values,
    //     one more than op-19 takes: neither form carries it.
    suspend fun tick() { }
    @Composable fun SuspendLambdaArg(a: Int, b: Int, c: Int, d: Int, e: Int, f: Int, g: Int, h: Int, i: Int, j: Int, k: Int, l: Int, m: Int, n: Int, o: Int, p: Int, q: Int) {
      Sink(suspend { tick(); a + b + c + d + e + f + g + h + i + j + k + l + m + n + o + p + q })
    }

    // (3) a `remember` whose CALCULATION is a forwarded PARAM (no literal to reconstruct) in VALUE
    //     position — a distinct cause from either of the above, and it must not be reported as the same
    //     "argument matches no classifier" as them. (A keyless literal converts, a keyed one through
    //     op-36, and a suspend-RETURNING literal converts too — op-19 carries the whole literal as
    //     compiled code.)
    @Composable fun RememberValueArg(f: () -> Int) { Sink(remember(calculation = f)) }

    // (4) Value composables called WITH arguments. The arg-carrying path converts the first pair;
    //     the second pair is what it still declines, each for a different reason the exclusion sidecar must name.
    @Composable fun plain(times: Int): String = times.toString()
    @Composable fun String.decorate(times: Int): String = this.repeat(times)
    @Composable fun OneGateCallee() { Sink(plain(2)) }
    @Composable fun TwoGateCallee(s: String) { Sink(s.decorate(2)) }
    @Composable private fun hush(times: Int): String = times.toString()
    @Composable inline fun loud(times: Int): String = times.toString()
    @Composable fun PrivateArgCallee() { Sink(hush(2)) }
    @Composable fun InlineArgCallee() { Sink(loud(2)) }

    // (5) A callee that OWNS a dedicated op-14 path. It also matches "a @Composable value call with
    //     supplied arguments", so before the ordering fix it was reported as the all-masked invoker
    //     contract — which has nothing to do with why it declined. (Here it declines because the
    //     resource path requires a DrawableResource param and this one takes an Int.)
    @Composable fun DedicatedPathCallee() { Sink(org.jetbrains.compose.resources.painterResource(1)) }

    // (6) A PLAIN extension callee no registrar can see (private): op-13's to encode, never op-14's, so op-14's
    //     receiver contract is no gate on it, and blaming the receiver (as for `Modifier.border`) is wrong.
    // Refused by its vararg (a file-private extension is registered from its own file).
    fun String.shout(vararg bang: Char): String = uppercase()
    @Composable fun PlainExtensionCallee() { Sink("a".shout()) }

    // (7) A braced arm that pushes, beside one that cannot: the cause is the other arm's, never the braces.
    @Composable fun BracedArmBesideRefused(c: Boolean, arr: Array<String>) {
      Sink(if (c) { "ok" } else consumeSet(setOf(*arr)))
    }

    // (8) Named arguments out of parameter order. K2 binds `second` and `first` to temps in SOURCE order, so the
    //     cause is the temp that does not bind (`hush`, private), not the first one the call reads in PARAMETER
    //     order (`plain`, which converts).
    @Composable fun TwoSlots(text: String, first: String = "", second: String = "") {}
    @Composable fun ReorderedArgs(s: String) { TwoSlots(s, second = hush(2), first = plain(3)) }

    // (9) An event lambda in a generic composable. `{ onSelect(dest) }` rides the data form (op-47, with op-50 calling
    //     the captured callback), which nothing typed by `T` reaches. A four-argument callback is past op-50's arity,
    //     so that lambda can only ride its compiled baseline (op-19), and op-19 cannot hoist a copy that mentions the
    //     enclosing `T`: that is the blocker, in an argument and in a registered call's argument.
    data class Dest<T : Any>(val label: String, val route: T)
    @Composable fun Pick(label: String, onClick: () -> Unit) {}
    fun wrap(onClick: () -> Unit): String = "w"
    @Composable fun <T : Any> GenericPicker(dest: Dest<T>, onSelect: (Dest<T>, Int, Int, Int) -> Unit) {
      Pick(dest.label, onClick = { onSelect(dest, 1, 2, 3) })
    }
    @Composable fun <T : Any> GenericWrapped(dest: Dest<T>, onSelect: (Dest<T>, Int, Int, Int) -> Unit) {
      Text(wrap { onSelect(dest, 1, 2, 3) })
    }
    @Composable fun <T : Any> GenericPickerAsData(dest: Dest<T>, onSelect: (Dest<T>) -> Unit) {
      Pick(dest.label, onClick = { onSelect(dest) })
    }
    @Composable fun PlainPicker(label: String, onSelect: (String) -> Unit) { Pick(label, onClick = { onSelect(label) }) }

    // (10) An event lambda in nested content with two captures: `a` rides the content's capture of the body's slot,
    //      `b` is a `var` no frame binds, so op-19's refusal names `b`.
    @Composable fun Frame(content: @Composable () -> Unit) {}
    fun consume2(x: String, y: String) {}
    @Composable fun TwoCaptures(s: String) {
      val a = s
      var b = s
      Frame { Pick(a, onClick = { consume2(a, b) }) }
    }

    // (11) An event lambda the data form refuses (a live template) and op-19 carries, then an argument that fails: the
    //      exclusion sidecar names that argument, not the lambda op-19 recovered.
    @Composable fun Labeled2(onClick: () -> Unit, label: String) {}
    fun say(x: String) {}
    @Composable fun RecoveredThenFails(s: String, arr: Array<String>) {
      Labeled2(onClick = { say("${'$'}s!") }, label = consumeSet(setOf(*arr)))
    }
    // (12) A non-composable lambda holding a nested `@Composable` one (the `LazyColumn { item { … } }` shape). Only
    //      the real Compose plugin types the nested lambda composable, which is why this sits in this harness: the
    //      call runs on the nested lambda's own composer, so op-19 carries the outer lambda. The `for` keeps the outer
    //      lambda off the data form.
    interface ListScopeLike { fun item(content: @Composable () -> Unit) }
    @Composable fun ListLike(content: ListScopeLike.() -> Unit) {}
    @Composable fun ListWithItem(titles: List<String>) { ListLike { for (t in titles) { item { Text(t) } } } }
    // …and the same with the lambda in a registered call's argument (the stackable ladder).
    fun wrap2(onClick: () -> Unit, label: String): String = label
    @Composable fun RecoveredThenFailsNested(s: String, arr: Array<String>) {
      Text(wrap2({ say("${'$'}s!") }, consumeSet(setOf(*arr))))
    }
  """

  /**
   * A stand-in for the real Compose-resources declaration. The diagnostic branch under test is
   * package+name based (it answers "who owns this callee", not "would it have converted"), so a fixture
   * declaration in the same package with the same name is exactly the input it reads.
   */
  private val resourcesFixture = """
    package org.jetbrains.compose.resources
    import androidx.compose.runtime.Composable
    @Composable fun painterResource(id: Int): String = id.toString()
  """

  private fun sidecarJson(): String {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("arg-deep-cause"),
      moduleName = "pre-arg-deep-cause",
      sources = mapOf("Screen.kt" to fixture, "Resources.kt" to resourcesFixture),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
      // The fixture calls `remember { … }` (inline), the same reason as in `ProducerExclusionCensusTest`.
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val f = File(r.moduleBuildDir, ProducerExclusionsWriter.RELATIVE_PATH)
    assertTrue(
      "the producer exclusion sidecar must be written to $f; messages: ${r.messages.joinToString("\n")}",
      f.isFile,
    )
    return f.readText()
  }

  /**
   * The recorded detail text for [simpleName]. A plain text probe, as in `ProducerExclusionCensusTest`: this
   * module has no JSON library on its test classpath, and the probe doubles as a pin on the emitted shape,
   * which is what consumers (the IDE pre-gate and other tools reading the sidecar) parse.
   */
  private fun detailsOf(json: String, simpleName: String): String {
    val at = json.indexOf("\"fqName\": \"demo.$simpleName\"")
    assertTrue("no record for demo.$simpleName in the sidecar", at >= 0)
    // Everything up to the next record's fqName: a declaration can carry several reasons.
    val next = json.indexOf("\"fqName\": \"demo.", at + 1)
    return if (next < 0) json.substring(at) else json.substring(at, next)
  }

  @Test
  fun `a braced arm that pushes is not the cause the exclusion sidecar names`() {
    val details = detailsOf(sidecarJson(), "BracedArmBesideRefused")
    assertTrue("the refused arm's own cause, the spread; got: $details", details.contains("vararg"))
    assertFalse("the braced arm pushes, so it is not named; got: $details", details.contains("\"ok\""))
  }

  @Test
  fun `a reordered named argument names the temp that does not bind, not the first one in parameter order`() {
    val details = detailsOf(sidecarJson(), "ReorderedArgs")
    assertTrue(
      "the refused temp, by its parameter and its callee's gate; got: $details",
      details.contains("argument `second: kotlin.String` (a reordered named argument) does not push") &&
        details.contains("it is private"),
    )
    assertFalse("`first = plain(3)` binds, so it is not named; got: $details", details.contains("argument `first"))
  }

  @Test
  fun `an event lambda is blamed on the baseline form's refusal, not on the data form's`() {
    val json = sidecarJson()
    assertFalse("a non-generic callback lambda converts", json.contains("\"fqName\": \"demo.PlainPicker\""))
    assertFalse(
      "a generic one converts as data, which nothing typed by `T` reaches",
      json.contains("\"fqName\": \"demo.GenericPickerAsData\""),
    )
    for (name in listOf("GenericPicker", "GenericWrapped")) {
      val details = detailsOf(json, name)
      assertTrue(
        "$name: op-19's refusal, the enclosing type parameter; got: $details",
        details.contains("deepest cause: op-19 refuses it: it mentions `T`, a type parameter of an enclosing declaration"),
      )
      assertTrue("$name: the data form's cause is kept after it; got: $details", details.contains("as data (op-47)"))
      assertTrue(
        "$name: the data form's cause is op-50's arity; got: $details",
        details.contains("op-50 refuses it: it takes 4 arguments, more than the 3 op-50 calls"),
      )
      val first = details.substringBefore("\"blockers\"")
      assertTrue("$name: one deepest cause per record; got: $first", Regex("deepest cause:").findAll(first).count() == 1)
    }
  }

  @Test
  fun `op-19's refusal names the capture no frame binds, not one an enclosing frame does`() {
    val details = detailsOf(sidecarJson(), "TwoCaptures")
    assertTrue("the unbound `var` is named; got: $details", details.contains("op-19 refuses it: it captures `b`"))
    assertFalse("`a` rides the content's capture; got: $details", details.contains("it captures `a`"))
  }

  @Test
  fun `a lambda op-19 recovered is not blamed for the next argument's refusal`() {
    val json = sidecarJson()
    for (name in listOf("RecoveredThenFails", "RecoveredThenFailsNested")) {
      val details = detailsOf(json, name)
      assertTrue("$name: the failing argument's own cause, the spread; got: $details", details.contains("vararg"))
      assertFalse("$name: op-47's note about the recovered lambda is gone; got: $details", details.contains("string template"))
    }
  }

  @Test
  fun `a composable call inside a nested composable lambda does not refuse op-19`() {
    val json = sidecarJson()
    assertFalse(
      "ListWithItem converts: `Text` runs on the nested lambda's composer; " + json.substringAfter("\"excluded\"").take(600),
      json.contains("\"fqName\": \"demo.ListWithItem\""),
    )
  }

  @Test
  fun `a plain extension callee is not blamed on op-14's receiver contract`() {
    val details = detailsOf(sidecarJson(), "PlainExtensionCallee")
    assertTrue("the fixture is refused, or the check below reads nothing; got: $details", details.contains("shout"))
    assertFalse("op-14 carries @Composable value calls only; got: $details", details.contains("op-14"))
  }

  /**
   * A value composable called with arguments goes through the arg-carrying op-14 path, and its refusal names that
   * path's gate. Both `plain(2)` and `s.decorate(2)` convert; for the calls the path still declines, the detail
   * names the arg-carrying gate and none of the receiver-only op-14 walls.
   */
  @Test
  fun `a value call with arguments names the arg-carrying gate that declined it`() {
    val json = sidecarJson()
    for (converted in listOf("OneGateCallee", "TwoGateCallee")) {
      assertFalse("$converted converts through the arg-carrying path now", json.contains("\"fqName\": \"demo.$converted\""))
    }
    val private = detailsOf(json, "PrivateArgCallee")
    assertTrue("the gate that fired, by name; got: $private", private.contains("the arg-carrying op-14 path declines it: it is private"))
    val inline = detailsOf(json, "InlineArgCallee")
    assertTrue("a different gate, by name; got: $inline", inline.contains("the arg-carrying op-14 path declines it: it is inline"))
    for (details in listOf(private, inline)) {
      for (retired in listOf("masks every user param", "curated shortlist", "receiver-only", "different arity contract")) {
        assertFalse("the retired wall `$retired` must not be named; got: $details", details.contains(retired))
      }
    }
  }

  @Test
  fun `a callee owning a dedicated op-14 path is not blamed on the masking contract`() {
    val details = detailsOf(sidecarJson(), "DedicatedPathCallee")
    assertTrue("must name the owning path; got: $details", details.contains("dedicated op-14 value path"))
    assertFalse(
      "must NOT blame the all-masked invoker contract, which is not why it declined; got: $details",
      details.contains("masks every user param"),
    )
    // …and neither of the two op-14 receiver-value gates may be listed against it: they govern
    // `composableValueCallOps`, and this callee is owned by `resourceValueCallOps`. A gate listed against
    // a callee whose path it does not govern is the same misattribution one level down.
    assertFalse(
      "the receiver-only contract does not govern a dedicated-path callee; got: $details",
      details.contains("no extension receiver"),
    )
    assertFalse(
      "nor does the curated receiver-value shortlist; got: $details",
      details.contains("curated shortlist"),
    )
  }

  @Test
  fun `a vararg argument is named as a vararg, not as its enclosing parameter`() {
    val d = detailsOf(sidecarJson(), "VarargArg")
    assertTrue(
      "the deepest cause must be reached through the enclosing call and named as a vararg; got: $d",
      d.contains("deepest cause") && d.contains("vararg"),
    )
  }

  @Test
  fun `a suspend lambda is named as suspension, not as its enclosing parameter`() {
    val d = detailsOf(sidecarJson(), "SuspendLambdaArg")
    assertTrue(
      "suspension is its own blocker and must be named as such; got: $d",
      d.contains("deepest cause") && d.contains("suspend"),
    )
  }

  @Test
  fun `three different causes are reported differently rather than sharing one label`() {
    // The point of the decomposition: without it all three would read identically ("argument … matches no
    // ArgSource classifier"), which mis-ranks the gaps in the histogram.
    val json = sidecarJson()
    val causes = listOf("VarargArg", "SuspendLambdaArg", "RememberValueArg").map { name ->
      val d = detailsOf(json, name)
      Regex("deepest cause: ([^\"]*)").find(d)?.groupValues?.get(1)?.trim()
        ?: error("no deepest cause recorded for $name; got: $d")
    }
    assertTrue(
      "every one of the three must carry a deepest cause; got: $causes",
      causes.all { it.isNotBlank() },
    )
    assertTrue(
      "the three causes must be DISTINCT — sharing a label is the conflation this change removes; got: $causes",
      causes.toSet().size == 3,
    )
  }

  @Test
  fun `the diagnosis never leaks a staged op into the produced stream`() {
    // `stackablePushOps` stages ops as a side effect, and the diagnosis probes it repeatedly. A leaked staged
    // op would corrupt a real stream, so every probe is wrapped in mark/restore. The observable proof is that
    // a body which does convert is unaffected by failing neighbours in the same file: the manifest must still
    // be written and parseable, with no record for the covered declaration.
    val json = sidecarJson()
    assertFalse(
      "a covered declaration must not appear in the EXCLUSION sidecar at all",
      json.contains("\"fqName\": \"demo.Text\""),
    )
  }
}
