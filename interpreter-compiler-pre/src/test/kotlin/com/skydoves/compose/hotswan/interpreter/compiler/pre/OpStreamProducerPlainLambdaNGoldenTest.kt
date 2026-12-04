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

/**
 * Producer half of the n-ary plain-lambda data form (op-47); the runtime half is
 * `PlainLambdaNInterpreterTest` on the Kotlin/Native runtime.
 *
 * On op-19 a lambda body is addressed by a registered body fingerprint, so an edit moves the fp, the id is
 * foreign on the installed binary, and the reload falls back to a warm restart. When the body converts under
 * the plain grammar it instead crosses as a nested plain stream (`[…caps…, 47, nestedIdx, arity, capCount]`)
 * whose only ids are baseline call-site-registered ones, so an edited body re-encodes as fresh data with zero
 * foreign ids. What these pin:
 *
 *  1. an event lambda with one invocation param and one capture (an outer stored local) converts as data:
 *     the capture is pushed (`[16, slot]`), the op carries `arity 1, capCount 1`, and the nested body reads
 *     `params[0]` (the invocation arg) then `params[1]` (the capture), the [invocation args] + [captures]
 *     order contract;
 *  2. a delegate-write body (`onClick = { expanded = !expanded }`) converts as data too, carrying the op-43
 *     setter with the specialized registry id: the id formula renders the registry's real member per
 *     specialization (pinned here for `MutableState.value=` and `MutableIntState.intValue=`), never a generic
 *     `.value=` id that no runtime registers for a primitive State;
 *  3. a suspend body stays op-42 (suspendLambdaOps runs first in both ladders; op-47 refuses suspend);
 *  4. a lambda in nested content reading the top body's local converts through op-19, taking the value from
 *     the content's capture of its slot.
 */
class OpStreamProducerPlainLambdaNGoldenTest {

  @get:Rule
  public val tmp: TemporaryFolder = TemporaryFolder()

  private val OP_PLAIN_N = 47

  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.getValue
    import androidx.compose.runtime.setValue
    import androidx.compose.runtime.mutableIntStateOf
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.remember

    @Composable fun Label(text: String) { }
    @Composable fun Input(onChange: (String) -> Unit) { }
    @Composable fun Clickable(onClick: () -> Unit) { }
    @Composable fun Holder(content: @Composable () -> Unit) { }
    class FocusReq { fun request() { } }
    @Composable fun Effect(key: Any?, block: suspend FocusReq.() -> Unit) { }
    fun record(v: String, tag: String) { }

    // (1) the target shape: 1 invocation param (`v`) + 1 capture (`tag`, an outer stored local).
    @Composable fun CaptureParamHost() {
      val tag = "t"
      Input(onChange = { v -> record(v, tag) })
    }

    // (2) delegate-WRITE bodies — convert as data with the SPECIALIZED setter ids.
    @Composable fun DelegateWriteClickHost() {
      var expanded by remember { mutableStateOf(false) }
      Clickable(onClick = { expanded = !expanded })
      Label(expanded.toString())
    }

    // (2b) the primitive-State write that exposed the false-covered id split-brain: the setter id must
    // be `MutableIntState.intValue=`, never `MutableIntState.value=`.
    @Composable fun IntStateWriteClickHost() {
      var count by remember { mutableIntStateOf(0) }
      Clickable(onClick = { count = count + 1 })
      Label(count.toString())
    }

    // (2c) a FUNCTION-VALUE invocation body rides the data form through op-50…
    @Composable fun FunctionValueInvokeHost(cb: () -> Unit) {
      Clickable(onClick = { cb() })
    }
    // …and past op-50's arity it still does, the control that the data form refuses rather than guesses.
    @Composable fun FunctionValueWideHost(cb: (Int, Int, Int, Int) -> Unit) {
      Clickable(onClick = { cb(1, 2, 3, 4) })
    }
    // (2d) op-50 with an argument, in a composable VALUE position, as a composable STATEMENT, and in a suspend body
    //      that reads the callback as a capture, alone and inside a statement `if` (as in
    //      `LaunchedEffect { if (…) onPrivacyNoticeNeeded() }`).
    @Composable fun FunctionValueArgHost(onSelect: (String) -> Unit, label: String) {
      Clickable(onClick = { onSelect(label) })
    }
    @Composable fun FunctionValueValueHost(format: (Int) -> String) {
      Label(format(1))
    }
    @Composable fun NullableFunctionValueHost(format: ((Int) -> String)?) {
      Label(format?.invoke(1) ?: "none")
    }
    @Composable fun FunctionValueStatementHost(onShown: () -> Unit) {
      onShown()
      Label("x")
    }
    @Composable fun FunctionValueEffectHost(onDone: () -> Unit) {
      Effect("k") { onDone() }
    }
    @Composable fun FunctionValueEffectIfHost(onDone: () -> Unit, flag: Boolean) {
      Effect("k") { if (flag) { onDone() } }
    }
    // (2e) statement conditionals in data lambdas: op-22 whose arms end in op-25, then op-44. An if with no else, an
    //      if/else, a subject `when`, a safe call, an event lambda's `if`, and an arm that refuses after a call that
    //      converts (the exclusion sidecar must name the refusal, not the call).
    @Composable fun EffectIfElseHost(onA: () -> Unit, onB: () -> Unit, flag: Boolean) {
      Effect("k") { if (flag) onA() else onB() }
    }
    @Composable fun EffectWhenHost(onA: () -> Unit, onB: () -> Unit, n: Int) {
      Effect("k") { when (n) { 1 -> onA(); 2 -> onB() } }
    }
    @Composable fun EffectSafeCallHost(maybe: (() -> Unit)?) {
      Effect("k") { maybe?.invoke() }
    }
    @Composable fun ClickIfHost(onDone: () -> Unit, flag: Boolean) {
      Clickable(onClick = { if (flag) onDone() })
    }
    // The anonymous object declares a class, which op-19 cannot hoist, so the arm's own refusal stays the body's.
    @Composable fun EffectIfRefusedArmHost(onDone: () -> Unit, flag: Boolean) {
      Effect("k") { if (flag) { onDone(); var n = 0; n += 1 }; object {} }
    }
    @Composable fun RunIfHost(onDone: () -> Unit, flag: Boolean) {
      Clickable(onClick = { run { if (flag) onDone() } })
    }
    // A suspend function value awaits, which no data lambda can; the compiled lambda rides op-19.
    @Composable fun SuspendFunctionValueHost(refresh: suspend () -> Unit) {
      Effect("k") { refresh() }
    }

    // (3) a SUSPEND body — must stay on op-42 (the suspend shim), never op-47.
    @Composable fun SuspendHost() {
      val req = remember { FocusReq() }
      Effect("k") { req.request() }
    }

    // (4) a lambda inside nested CONTENT reading the TOP body's local: the data form resolves one frame out and
    // refuses; op-19 takes it from the content's capture of the local's slot.
    @Composable fun TwoDeepHost() {
      val tag = "t"
      Holder { Input(onChange = { v -> record(v, tag) }) }
    }
  """

  private fun manifestText(): String {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("plain-lambda-n"),
      moduleName = "pre-plain-lambda-n",
      sources = mapOf("Screen.kt" to fixture),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val exclusions = r.opStreamManifest.parentFile.parentFile
      .walkTopDown().firstOrNull { it.name == "op-stream-producer-exclusions.json" }
    return r.opStreamManifest.readText() + "\n=== exclusions ===\n" + (exclusions?.readText() ?: "(none)")
  }

  private fun streamOf(text: String, host: String, paramSig: String = ""): String =
    Regex(
      "\\{[^{]*\"funKey\": ${"demo.$host($paramSig)".hashCode()}.*?(?=\\{[^{]*\"funKey\"|\"reloadableDecls\")",
      RegexOption.DOT_MATCHES_ALL,
    ).find(text)?.value ?: error("no stream for $host in $text")

  @Test
  fun `an edited-body event lambda with one capture and one invocation param converts as data`() {
    val text = manifestText()
    assertTrue(
      "CaptureParamHost must be covered — the one-param, one-capture target shape; $text",
      Regex("\"key\": \"demo\\.CaptureParamHost\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    val stream = streamOf(text, "CaptureParamHost")
    assertTrue(
      "op-47 must appear with arity 1 (the invocation param) and capCount 1 (the outer local); " +
        "stream: $stream",
      Regex("$OP_PLAIN_N, \\d+, 1, 1").containsMatchIn(stream),
    )
    assertTrue(
      "the nested body must invoke the registered `record` by its baseline call-site id — the whole " +
        "vocabulary-wall point (no fp anywhere); stream: $stream",
      stream.contains("demo.record(kotlin.String,kotlin.String)".hashCode().toString()),
    )
    assertFalse(
      "no op-19 registered-fp form may remain in the stream (the data form supersedes it); stream: $stream",
      Regex("[\\[ ]19, -?\\d+, [01][,\\]]").containsMatchIn(stream),
    )
  }

  @Test
  fun `a delegate-write body converts as data with the specialized setter id`() {
    val text = manifestText()
    assertTrue(
      "DelegateWriteClickHost must be covered; $text",
      Regex("\"key\": \"demo\\.DelegateWriteClickHost\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    val stream = streamOf(text, "DelegateWriteClickHost")
    assertTrue(
      "the onClick must ride op-47 (delegate captured, zero invocation params); stream: $stream",
      Regex("$OP_PLAIN_N, \\d+, 0, 1").containsMatchIn(stream),
    )
    assertTrue(
      "the nested body must carry op-43 with the MutableState.value= universal id; stream: $stream",
      stream.contains("androidx.compose.runtime.MutableState.value=".hashCode().toString()),
    )
    assertFalse(
      "the op-19 registered-fp form must be gone for this body; stream: $stream",
      Regex("[\\[ ]19, -?\\d+, [01][,\\]]").containsMatchIn(stream),
    )
  }

  @Test
  fun `a primitive-State write carries the specialized intValue setter id — never the broken value= id`() {
    val text = manifestText()
    val stream = streamOf(text, "IntStateWriteClickHost")
    assertTrue(
      "the setter id must be the registry's MutableIntState.intValue= — rendering .value= here would be a " +
        "false-covered id no runtime registers; stream: $stream",
      stream.contains("androidx.compose.runtime.MutableIntState.intValue=".hashCode().toString()),
    )
    assertFalse(
      "the broken uniform id must never be emitted again; stream: $stream",
      stream.contains("androidx.compose.runtime.MutableIntState.value=".hashCode().toString()),
    )
  }

  @Test
  fun `a function-value invocation body rides the data form through op-50, and past its arity stays op-19`() {
    val text = manifestText()
    val stream = streamOf(text, "FunctionValueInvokeHost", "kotlin.Function0")
    assertTrue(
      "the body pushes `cb` as the lambda's capture 0 and builds an arity-0 data lambda; stream: $stream",
      stream.contains("\"ops\": [8, 0, $OP_PLAIN_N, 0, 0, 1, 9, "),
    )
    assertTrue(
      "the data lambda loads its capture and calls it with no arguments, discarding the result; stream: $stream",
      stream.contains("\"ops\": [8, 0, 50, 0, 44]"),
    )
    val wide = streamOf(text, "FunctionValueWideHost", "kotlin.Function4")
    assertTrue(
      "a four-argument call is past op-50's arity: the body keeps the op-19 registered route; stream: $wide",
      Regex("[\\[ ]19, -?\\d+, 1[,\\]]").containsMatchIn(wide),
    )
    assertFalse("no data form past op-50's arity; stream: $wide", Regex("[\\[ ]$OP_PLAIN_N, ").containsMatchIn(wide))
  }

  @Test
  fun `op-50 calls a function value with arguments, in a value position, as a statement and in a suspend body`() {
    val text = manifestText()
    val arg = streamOf(text, "FunctionValueArgHost", "kotlin.Function1,kotlin.String")
    assertTrue(
      "the body pushes `onSelect` and `label` as captures 0 and 1 of an arity-0 data lambda; stream: $arg",
      arg.contains("\"ops\": [8, 0, 8, 1, $OP_PLAIN_N, 0, 0, 2, 9, "),
    )
    assertTrue(
      "the lambda calls capture 0 with capture 1 and discards the result; stream: $arg",
      arg.contains("\"ops\": [8, 0, 8, 1, 50, 1, 44]"),
    )
    val value = streamOf(text, "FunctionValueValueHost", "kotlin.Function1")
    assertTrue(
      "a value position pushes `format` and its argument, and calls it for the EXIT's argument; stream: $value",
      value.contains("\"ops\": [8, 0, 7, 0, 50, 1, "),
    )
    val nullable = streamOf(text, "NullableFunctionValueHost", "kotlin.Function1")
    assertTrue(
      "`format?.invoke(1) ?: \"none\"` keeps its null check: the temp is compared with null, then op-22, then the elvis; " +
        "stream: $nullable",
      nullable.contains("\"ops\": [8, 0, 15, 0, 16, 0, 25, 23, 22, 0, 1, 26, 2, 9, "),
    )
    assertTrue(
      "op-50 sits only in the non-null arm, calling the temp; stream: $nullable",
      nullable.contains("{\"ops\": [25], ") && nullable.contains("{\"ops\": [16, 0, 7, 0, 50, 1], "),
    )
    val statement = streamOf(text, "FunctionValueStatementHost", "kotlin.Function0")
    assertTrue(
      "a composable statement calls `onShown` and discards the result; stream: $statement",
      statement.contains("\"ops\": [8, 0, 50, 0, 44, "),
    )
    val effect = streamOf(text, "FunctionValueEffectHost", "kotlin.Function0")
    assertTrue(
      "the suspend body (op-42, its receiver param 0) calls its captured callback, param 1; stream: $effect",
      effect.contains("\"ops\": [8, 1, 50, 0, 44]"),
    )
    val effectIf = streamOf(text, "FunctionValueEffectIfHost", "kotlin.Function0,kotlin.Boolean")
    assertTrue(
      "the `if` in the suspend body reads `flag` (capture 0, param 1) and runs op-22 then pops; stream: $effectIf",
      effectIf.contains("\"ops\": [8, 1, 22, 0, 1, 44]"),
    )
    assertTrue(
      "its arm calls `onDone` (param 2) and pushes the value op-22 owes; with no else, the else arm is that push alone; " +
        "stream: $effectIf",
      effectIf.contains("{\"ops\": [8, 2, 50, 0, 44, 25], ") && effectIf.contains("{\"ops\": [25], "),
    )
    // The lambda that calls it is compiled code on op-19, its one capture the value itself: no op-50 anywhere.
    val suspendValue = streamOf(text, "SuspendFunctionValueHost", "kotlin.coroutines.SuspendFunction0")
    assertTrue("a suspend function value is called by the hoisted lambda; stream: $suspendValue", Regex("8, 0, 19, -?\\d+, 1, ").containsMatchIn(suspendValue))
    assertFalse("and never through op-50; stream: $suspendValue", Regex("\\b50, ").containsMatchIn(suspendValue))
  }

  /** Statement conditionals in data lambdas: op-22 whose arms end in op-25, then op-44 (no new opcode). */
  @Test
  fun `a statement if or when in a data lambda runs its arms and pops the value op-22 owes`() {
    val text = manifestText()
    val ifElse = streamOf(text, "EffectIfElseHost", "kotlin.Function0,kotlin.Function0,kotlin.Boolean")
    assertTrue(
      "if/else: `flag`, `onA`, `onB` are captures 0-2 (params 1-3); each arm calls its callback; stream: $ifElse",
      ifElse.contains("\"ops\": [8, 1, 22, 0, 1, 44]") && ifElse.contains("{\"ops\": [8, 2, 50, 0, 44, 25], ") &&
        ifElse.contains("{\"ops\": [8, 3, 50, 0, 44, 25], "),
    )
    val subject = streamOf(text, "EffectWhenHost", "kotlin.Function0,kotlin.Function0,kotlin.Int")
    assertTrue(
      "a subject `when` binds its temp, compares it, and folds its second branch into the else arm; stream: $subject",
      subject.contains("\"ops\": [8, 1, 15, 0, 16, 0, 7, 0, 23, 22, 1, 2, 44]") &&
        subject.contains("{\"ops\": [16, 0, 7, 0, 23, 22, 1, 2], ") &&
        subject.contains("{\"ops\": [8, 3, 50, 0, 44, 25], "),
    )
    val safe = streamOf(text, "EffectSafeCallHost", "kotlin.Function0")
    assertTrue(
      "`maybe?.invoke()` as a statement: the null arm only pushes, the other calls the temp; stream: $safe",
      safe.contains("\"ops\": [8, 1, 15, 0, 16, 0, 25, 23, 22, 0, 1, 44]") &&
        safe.contains("{\"ops\": [25], ") && safe.contains("{\"ops\": [16, 0, 50, 0, 44, 25], "),
    )
    val click = streamOf(text, "ClickIfHost", "kotlin.Function0,kotlin.Boolean")
    assertTrue(
      "an event lambda's `if` (no else) rides op-47 as a statement, with no op-45; stream: $click",
      click.contains("\"ops\": [8, 1, 8, 0, $OP_PLAIN_N, 0, 0, 2, 9, ") &&
        click.contains("\"ops\": [8, 0, 22, 0, 1, 44]") && click.contains("{\"ops\": [8, 1, 50, 0, 44, 25], "),
    )
    val run = streamOf(text, "RunIfHost", "kotlin.Function0,kotlin.Boolean")
    assertTrue(
      "inside an inline `run`'s lambda (a registered call's data argument, its captures relayed from the event " +
        "lambda's) the `if` is a statement too; stream: $run",
      run.contains("\"ops\": [8, 0, 8, 1, $OP_PLAIN_N, 0, 0, 2, 13, ") && run.contains("\"ops\": [8, 0, 22, 0, 1, 44]"),
    )
    val refused = Regex(
      "\"key\": \"demo\\.EffectIfRefusedArmHost\\([^)]*\\)\"[^}]*?\"detail\": \"([^\"]*)\"",
    ).find(text)?.groupValues?.get(1) ?: error("no exclusion record for EffectIfRefusedArmHost in $text")
    assertTrue(
      "the arm's refusal is the `var`, found by converting the arm, not the call before it; got: $refused",
      refused.contains("an `if`/`when` in a data lambda (a BRANCH statement did not convert — LOCAL_VAR"),
    )
  }

  @Test
  fun `a suspend body stays on op-42 — never the plain data form`() {
    val text = manifestText()
    assertTrue(
      "SuspendHost must be covered via the suspend shim; $text",
      Regex("\"key\": \"demo\\.SuspendHost\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    val stream = streamOf(text, "SuspendHost")
    assertTrue(
      "op-42 must carry the suspend body (arity 1 receiver, capCount 1); stream: $stream",
      Regex("42, \\d+, 1, 1").containsMatchIn(stream),
    )
    assertFalse(
      "a suspend body must never ride op-47; stream: $stream",
      Regex("[\\[ ]$OP_PLAIN_N, ").containsMatchIn(stream),
    )
  }

  /**
   * The capture rides the content's capture of the slot, and the renumbering pass keeps every capture index past
   * its ancestors' (`OpStreamProducerRegisteredCallGoldenTest` pins the indices, two deep included), so a deeper capture
   * cannot read a mis-indexed slot.
   */
  @Test
  fun `a lambda in nested content reading the body's local converts through op-19`() {
    val text = manifestText()
    assertTrue(
      "TwoDeepHost converts: op-19 takes `tag` from the content's capture of its slot; $text",
      Regex("\"key\": \"demo\\.TwoDeepHost\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
  }
}
