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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Producer half of `va[lr] x by remember { … }` (runtime half: `RememberValueSlotInterpreterTest` on the
 * Kotlin/Native iOS-simulator runtime).
 *
 * `var x by remember { mutableStateOf(v) }` is the most common local-state idiom in Compose, and the
 * remember family is the most common `DELEGATED_LOCAL_UNSUPPORTED` shape. What these pin:
 *
 *  1. a `var by remember { mutableStateOf }` body converts, including `var`, which every other delegate
 *     path refuses, because writes ride op-19 captures as compiled `setValue` (no setter op exists, and a
 *     body-position write still bails naturally at that statement);
 *  2. the emitted chain is op-19 (the calculation as a registered baseline lambda) → op-34 (the low-level
 *     remember + slot bind) → reads hop `State.value`;
 *  3. the keyed overload `remember(key) { … }` still bails with a named cause: op-34 does not model
 *     key-driven re-initialization, and converting it anyway would freeze the state across key changes.
 */
class OpStreamProducerRememberDelegateGoldenTest {

  @get:Rule
  public val tmp: TemporaryFolder = TemporaryFolder()

  private val OP_REMEMBER_VALUE_SLOT = 34
  private val OP_INVOKE_COMPOSABLE_VALUE = 14
  private val stateValueGetterId = "androidx.compose.runtime.State.value".hashCode()
  private val rememberSaveableLegacyExitId =
    "androidx.compose.runtime.saveable.rememberSaveable(kotlin.Function0)".hashCode()
  private val rememberSaveableHsaverExitId =
    "androidx.compose.runtime.saveable.rememberSaveable(kotlin.Function0,#hsaver)".hashCode()
  private val moodSaverBundleId =
    "com.skydoves.compose.hotswan.ios.hotswanEnumStateSaver(demo.Mood)".hashCode()
  private val rememberSaveable2ExitId =
    "androidx.compose.runtime.saveable.rememberSaveable(kotlin.Function0,#2)".hashCode()

  /** The saveable package as fixture source, same rationale as the registrar test's stub. */
  private val saveableStub = """
    package androidx.compose.runtime.saveable

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.remember

    interface Saver<Original, Saveable : Any>
    private object AutoSaver : Saver<Any?, Any>
    @Suppress("UNCHECKED_CAST")
    fun <T> autoSaver(): Saver<T, Any> = AutoSaver as Saver<T, Any>

    @Composable
    fun <T : Any> rememberSaveable(
      vararg inputs: Any?,
      saver: Saver<T, out Any> = autoSaver(),
      key: String? = null,
      init: () -> T,
    ): T = remember { init() }

    // Compose 1.11's NEW 2-param overload — an only-init call site (`rememberSaveable { … }`) resolves
    // HERE (no defaults used beats defaults used), NOT to the 4-param one above. A single-overload
    // stub would not model it, and real-world bails on this overload would stay invisible to this
    // golden (the real klib has srcParams=2).
    @Composable
    fun <T : Any> rememberSaveable(
      vararg inputs: Any?,
      init: () -> T,
    ): T = remember { init() }
  """

  /** The pre-1.11 saveable API: only the 4-param overload, whose deployed legacy id must not move. */
  private val legacySaveableStub = """
    package androidx.compose.runtime.saveable

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.remember

    interface Saver<Original, Saveable : Any>
    private object AutoSaver : Saver<Any?, Any>
    @Suppress("UNCHECKED_CAST")
    fun <T> autoSaver(): Saver<T, Any> = AutoSaver as Saver<T, Any>

    @Composable
    fun <T : Any> rememberSaveable(
      vararg inputs: Any?,
      saver: Saver<T, out Any> = autoSaver(),
      key: String? = null,
      init: () -> T,
    ): T = remember { init() }
  """

  /** The hotswan-ios saver package as fixture source (the -pre HotswanIosSaverStubs shape, minimal). */
  private val hotswanIosStub = """
    package com.skydoves.compose.hotswan.ios

    import androidx.compose.runtime.MutableState
    import androidx.compose.runtime.saveable.Saver

    @Suppress("UNCHECKED_CAST", "UNUSED_PARAMETER")
    fun <E : Enum<E>> hotswanEnumStateSaver(values: Array<E>): Saver<MutableState<E>, Any> = TODO()

    @androidx.compose.runtime.Composable
    @androidx.compose.runtime.ReadOnlyComposable
    @Suppress("UNUSED_PARAMETER")
    fun hotswanStateKey(ordinal: Int, fp: Int): String = TODO()
  """

  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.getValue
    import androidx.compose.runtime.setValue
    import androidx.compose.runtime.mutableIntStateOf
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.remember

    @Composable fun Label(text: String) { }
    @Composable fun Button(onClick: () -> Unit, label: String) { }

    // THE idiom — the most common delegated-local body. `var`, written only from the event lambda.
    @Composable fun ToggleHost() {
      var expanded by remember { mutableStateOf(false) }
      Label(expanded.toString())
    }

    // The PRIMITIVE specialization: `mutableIntStateOf` delegates read through `IntState.value`
    // (`var selectedIndex by remember { mutableIntStateOf(0) }` — the Switcher family).
    @Composable fun IntStateHost() {
      var count by remember { mutableIntStateOf(0) }
      Label(count.toString())
    }

    // val works identically (reads only).
    @Composable fun ReadOnlyHost() {
      val label by remember { mutableStateOf("hi") }
      Label(label)
    }

    //  the event lambda WRITES the delegated local. Its accessor calls are captures of the
    // DELEGATE (rebound injector-side to State.value), so the body converts INCLUDING the onClick.
    @Composable fun ClickHost() {
      var expanded by remember { mutableStateOf(false) }
      Button(onClick = { expanded = !expanded }, label = expanded.toString())
    }

    //  the KEYED overload rides op-36 (`[36, n, slot]`): key-driven re-initialization is modeled
    // by the runtime (holder carries the key snapshot; factory re-runs IFF a key changed).
    @Composable fun KeyedHost(key: Int) {
      val v by remember(key) { mutableStateOf(key) }
      Label(v.toString())
    }

    // KEYED rememberSaveable: its keys ride the `inputs` vararg, which the curated op-14 invoker cannot thread; the
    // delegate takes the arg-carrying op-14, which carries them as one list (op-35).
    @Composable fun KeyedSaveableHost(key: Int) {
      val v by androidx.compose.runtime.saveable.rememberSaveable(key) { mutableStateOf(key) }
      Label(v.toString())
    }

    //  the rememberSaveable idiom: rides op-14 into the REAL function.
    @Composable fun SaveableHost() {
      var expanded by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
      Label(expanded.toString())
    }

    //  the STATEMENT form: x IS the remembered value (no delegate), reads are plain slot loads.
    // ScrollStateLike is exactly the `remember { ScrollState(0) }` shape the legacy const path declines.
    class ScrollStateLike(val initial: Int)
    @Composable fun StatementHost() {
      val scroll = remember { ScrollStateLike(0) }
      Label(scroll.initial.toString())
    }

    //  remember in ARG position: the most common named residual (`interactionSource =
    // remember { MutableInteractionSource() }`, `focusRequester = remember { FocusRequester() }`).
    class RequesterLike(val tag: Int)
    @Composable fun Consume(r: RequesterLike) { }
    @Composable fun ArgHost() {
      Consume(remember { RequesterLike(7) })
    }

    //  the saveable twin in ARG position: op-14 leaves the value on the stack, no slot needed.
    @Composable fun IntConsume(v: Int) { }
    @Composable fun SaveableArgHost() {
      IntConsume(androidx.compose.runtime.saveable.rememberSaveable { 41 })
    }

    //  a remembered value as a CHAIN RECEIVER (`remember { X() }.member`).
    @Composable fun ChainHost() {
      Label(remember { RequesterLike(9) }.tag.toString())
    }

    //  the [RememberSaveablePromoter]'s OWN promoted shape (enum state preservation): the ONE
    // supplied saver that must NOT bail — it rides the stream as a registered per-enum bundle into the
    // saver-carrying op-14 form. Written here exactly as the promoter's IR rewrite resolves it.
    enum class Mood { A, B }
    @Composable fun PromotedHost() {
      var mood by androidx.compose.runtime.saveable.rememberSaveable(
        saver = com.skydoves.compose.hotswan.ios.hotswanEnumStateSaver(Mood.values()),
      ) { mutableStateOf(Mood.A) }
      Label(mood.toString())
    }

    // The promoter's typed shapes, the state's type fingerprint as its last input and in its key
    // (`hotswanStateKey(<ordinal>, <fp>)`), written here exactly as the promoter's IR rewrite resolves them. Each rides
    // the arg-carrying value call: the key as a composable value call, an enum saver as its registered bundle. As a
    // delegate, in ARG position (`items = remember(eventDates) { … }`), keyed as a
    // delegate (`Switcher`), and as a statement binding (the harness probes' `val t = remember { … }`).
    @Composable fun TypedHost() {
      var n by androidx.compose.runtime.saveable.rememberSaveable(
        1234567,
        key = com.skydoves.compose.hotswan.ios.hotswanStateKey(0, 1234567),
      ) { mutableStateOf(0) }
      Label(n.toString())
    }
    @Composable fun TypedEnumHost() {
      var mood by androidx.compose.runtime.saveable.rememberSaveable(
        7654321,
        saver = com.skydoves.compose.hotswan.ios.hotswanEnumStateSaver(Mood.values()),
        key = com.skydoves.compose.hotswan.ios.hotswanStateKey(0, 7654321),
      ) { mutableStateOf(Mood.A) }
      Label(mood.toString())
    }
    @Composable fun Choices(items: List<String>) { }
    @Composable fun TypedKeyedArgHost(k: Int) {
      Choices(
        androidx.compose.runtime.saveable.rememberSaveable(
          k,
          2345678,
          key = com.skydoves.compose.hotswan.ios.hotswanStateKey(0, 2345678),
        ) { listOf("a", k.toString()) },
      )
    }
    @Composable fun TypedKeyedDelegateHost(k: Int) {
      var on by androidx.compose.runtime.saveable.rememberSaveable(
        k,
        3456789,
        key = com.skydoves.compose.hotswan.ios.hotswanStateKey(0, 3456789),
      ) { mutableStateOf(false) }
      Label(on.toString())
    }
    // The state itself handed on, as the probes' `KeyTicker(name, t)` does (a `t.value` read is covered elsewhere).
    @Composable fun StateSink(s: androidx.compose.runtime.MutableState<Int>) { }
    @Composable fun TypedStatementHost() {
      val t = androidx.compose.runtime.saveable.rememberSaveable(
        4567890,
        key = com.skydoves.compose.hotswan.ios.hotswanStateKey(0, 4567890),
      ) { mutableStateOf(0) }
      StateSink(t)
    }

    // NEGATIVE — a SUPPLIED saver would be dropped by the all-but-init invoker. Must bail.
    @Composable fun SaverHost() {
      val v by androidx.compose.runtime.saveable.rememberSaveable(
        saver = androidx.compose.runtime.saveable.autoSaver(),
      ) { mutableStateOf(1) }
      Label(v.toString())
    }
  """

  private fun manifestText(): String = compileFixture().opStreamManifest.readText()

  private fun compileFixture(): RealComposePreK2Compiler.Result {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("remember-delegate"),
      moduleName = "pre-remember-delegate",
      sources = mapOf("Saveable.kt" to saveableStub, "HotswanIos.kt" to hotswanIosStub, "Screen.kt" to fixture),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
      // `remember`/`getValue` are inline JVM-11 bytecode.
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    assertTrue("the op-stream manifest must be written", r.opStreamManifest.isFile)
    return r
  }

  @Test
  fun `var by remember mutableStateOf converts and emits the op-19 to op-34 chain`() {
    val text = manifestText()
    assertTrue(
      "ToggleHost must be covered — the var-by-remember idiom is the whole point; manifest: $text",
      Regex("\"key\": \"demo\\.ToggleHost\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    // The chain: the stream must carry op-34 and the State.value read hop. (The op-19 fingerprint is
    // span-derived and environment-sensitive, so the stable pins are the opcode and the getter id.)
    val toggleStream = Regex("\\{[^{]*\"funKey\": ${"demo.ToggleHost()".hashCode()}.*?\\}", RegexOption.DOT_MATCHES_ALL)
      .find(text)?.value ?: error("no stream for ToggleHost in $text")
    assertTrue(
      "the stream must perform the low-level remember (op $OP_REMEMBER_VALUE_SLOT); stream: $toggleStream",
      Regex("\\b$OP_REMEMBER_VALUE_SLOT\\b").containsMatchIn(toggleStream),
    )
    assertTrue(
      "each read must hop the State.value getter ($stateValueGetterId); stream: $toggleStream",
      toggleStream.contains(stateValueGetterId.toString()),
    )
  }

  @Test
  fun `mutableIntStateOf delegates convert with the IntState-value read hop`() {
    val text = manifestText()
    assertTrue(
      "IntStateHost must be covered — the primitive State family reads through IntState.value",
      Regex("\"key\": \"demo\\.IntStateHost\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    assertTrue(
      "the read hop must key \"androidx.compose.runtime.IntState.value\" — the formula-derived per-variant id",
      text.contains("androidx.compose.runtime.IntState.value".hashCode().toString()),
    )
  }

  @Test
  fun `val by remember converts too`() {
    val text = manifestText()
    assertTrue(
      "ReadOnlyHost must be covered; manifest: $text",
      Regex("\"key\": \"demo\\.ReadOnlyHost\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
  }

  @Test
  fun `an event lambda writing the delegated local converts with the delegate as its capture`() {
    val text = manifestText()
    assertTrue(
      "ClickHost must be covered — the onClick's accessor calls are captures now, not foreign hops",
      Regex("\"key\": \"demo\\.ClickHost\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    val stream = Regex("\\{[^{]*\"funKey\": ${"demo.ClickHost()".hashCode()}.*?\\}", RegexOption.DOT_MATCHES_ALL)
      .find(text)?.value ?: error("no stream for ClickHost in $text")
    // Delegate-write bodies ride the op-47 data form (edited bodies re-encode with zero foreign ids); the
    // delegate is the single capture, as op-47's capCount operand. See OpStreamProducerPlainLambdaNGoldenTest
    // for the specialized setter-id pins.
    assertTrue(
      "the onClick must ride op-47 with capCount 1 (the delegate); stream: $stream",
      Regex("47, \\d+, 0, 1\\b").containsMatchIn(stream),
    )
  }

  @Test
  fun `var by rememberSaveable converts through the op-14 EXIT under the RESOLVED overload's id`() {
    val text = manifestText()
    assertTrue(
      "SaveableHost must be covered — rememberSaveable is a common delegated body",
      Regex("\"key\": \"demo\\.SaveableHost\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    // Saveable 1.11: only-init resolves to the 2-param overload, so the #2 id, not the legacy one. Emitting
    // the legacy id here would make the registrar's invoker call a different overload than the compiled
    // code, and the saveable semantics would silently diverge.
    assertTrue(
      "the stream must carry the 2-param overload's EXIT id $rememberSaveable2ExitId",
      text.contains(rememberSaveable2ExitId.toString()),
    )
  }

  @Test
  fun `the pre-1_11 world still emits the DEPLOYED legacy id`() {
    // The legacy id string is a wire contract with installed binaries: the 1.11 overloads must not re-key the
    // 4-param overload.
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("remember-delegate-legacy"),
      moduleName = "pre-remember-delegate-legacy",
      sources = mapOf(
        "Saveable.kt" to legacySaveableStub,
        "Screen.kt" to """
          package demo

          import androidx.compose.runtime.Composable
          import androidx.compose.runtime.getValue
          import androidx.compose.runtime.setValue
          import androidx.compose.runtime.mutableStateOf

          @Composable fun Label(text: String) { }
          @Composable fun LegacySaveableHost() {
            var expanded by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
            Label(expanded.toString())
          }
        """,
      ),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val text = r.opStreamManifest.readText()
    assertTrue(
      "LegacySaveableHost must be covered in the single-overload world",
      Regex("\"key\": \"demo\\.LegacySaveableHost\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    assertTrue(
      "the 4-param overload must keep the DEPLOYED id $rememberSaveableLegacyExitId — re-keying it " +
        "strands installed binaries",
      text.contains(rememberSaveableLegacyExitId.toString()),
    )
  }

  @Test
  fun `statement-form remember converts with the value bound to a plain slot`() {
    val text = manifestText()
    assertTrue(
      "StatementHost must be covered — `val x = remember { NonConst() }` is the REMEMBER_SHAPE residual",
      Regex("\"key\": \"demo\\.StatementHost\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    val stream = Regex("\\{[^{]*\"funKey\": ${"demo.StatementHost()".hashCode()}.*?\\}", RegexOption.DOT_MATCHES_ALL)
      .find(text)?.value ?: error("no stream for StatementHost in $text")
    assertTrue(
      "the value must bind through op-$OP_REMEMBER_VALUE_SLOT; stream: $stream",
      Regex("\\b$OP_REMEMBER_VALUE_SLOT\\b").containsMatchIn(stream),
    )
  }

  /**
   * Every typed shape rides the arg-carrying value call with `saver` omitted (autoSaver) or pushed as the enum's
   * registered bundle, and its key as the composable value call `hotswanStateKey(<ordinal>, <fp>)`. The ids are
   * the registrar's contract strings, written out here and in `RememberSaveableExitRegistrationTest`, so the two
   * halves are pinned to the same ints; none rides the curated no-extras exit, whose invoker would drop the key.
   */
  @Test
  fun `the promoter's typed shapes ride the arg-carrying value call with their key`() {
    val r = compileFixture()
    val text = r.opStreamManifest.readText()
    val exclusions = r.producerExclusions.takeIf { it.isFile }?.readText().orEmpty()
    fun why(key: String) = Regex("\"key\": \"${Regex.escape(key)}\"[^\\]]*").find(exclusions)?.value ?: "no exclusion record"
    fun covered(key: String) = Regex("\"key\": \"${Regex.escape(key)}\"[^}]*\"covered\": true").containsMatchIn(text)
    fun stream(key: String) = Regex("\\{[^{]*\"funKey\": ${key.hashCode()}.*?\\}", RegexOption.DOT_MATCHES_ALL)
      .find(text)?.value ?: error("no stream for $key in $text")
    val keyFnId = "com.skydoves.compose.hotswan.ios.hotswanStateKey(kotlin.Int,kotlin.Int)".hashCode()
    val contract = "androidx.compose.runtime.saveable.rememberSaveable(kotlin.Array," +
      "androidx.compose.runtime.saveable.Saver,kotlin.String,kotlin.Function0)"
    val saverOmitted = "$contract@1".hashCode()
    for (fn in listOf("demo.TypedHost()", "demo.TypedKeyedArgHost(kotlin.Int)", "demo.TypedKeyedDelegateHost(kotlin.Int)", "demo.TypedStatementHost()")) {
      assertTrue("$fn must be covered; why: ${why(fn)}", covered(fn))
      assertTrue("$fn: the key [ordinal, fp, 14, key id, 2]; ${stream(fn)}", Regex("7, \\d+, 7, \\d+, $OP_INVOKE_COMPOSABLE_VALUE, $keyFnId, 2").containsMatchIn(stream(fn)))
      assertTrue("$fn: inputs, key and init supplied, saver omitted; ${stream(fn)}", stream(fn).contains("$OP_INVOKE_COMPOSABLE_VALUE, $saverOmitted, 3"))
      assertFalse("$fn: not the no-extras exit; ${stream(fn)}", stream(fn).contains("$OP_INVOKE_COMPOSABLE_VALUE, $rememberSaveableLegacyExitId,"))
    }
    val enumHost = "demo.TypedEnumHost()"
    assertTrue("$enumHost must be covered; why: ${why(enumHost)}", covered(enumHost))
    assertTrue("the enum saver pushes as its bundle; ${stream(enumHost)}", stream(enumHost).contains("13, $moodSaverBundleId, 0"))
    assertTrue("every parameter supplied; ${stream(enumHost)}", stream(enumHost).contains("$OP_INVOKE_COMPOSABLE_VALUE, ${contract.hashCode()}, 4"))
  }

  @Test
  fun `a supplied saver bails rather than being dropped`() {
    val text = manifestText()
    assertTrue(
      "SaverHost must stay uncovered — the invoker masks saver/key, so a supplied one would be DROPPED",
      Regex("\"key\": \"demo\\.SaverHost\\(\\)\"[^}]*\"covered\": false").containsMatchIn(text),
    )
  }

  @Test
  fun `remember in ARG position converts via op-34 plus a slot re-push`() {
    val text = manifestText()
    assertTrue(
      "ArgHost must be covered — `Consume(remember { RequesterLike(7) })` is the most common " +
        "named residual shape; manifest: $text",
      Regex("\"key\": \"demo\\.ArgHost\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    val stream = Regex("\\{[^{]*\"funKey\": ${"demo.ArgHost()".hashCode()}.*?\\}", RegexOption.DOT_MATCHES_ALL)
      .find(text)?.value ?: error("no stream for ArgHost in $text")
    // The suffix contract: op-34 binds slot s, then OP_LOAD_LOCAL (16) re-pushes the same slot; a
    // mismatched pair would push a stale/foreign slot as the argument.
    val pair = Regex("$OP_REMEMBER_VALUE_SLOT, (\\d+), 16, (\\d+)").find(stream)
      ?: error("no [op-34, slot, LOAD_LOCAL, slot] suffix in $stream")
    assertEquals(
      "the LOAD must re-push exactly the slot op-34 bound",
      pair.groupValues[1],
      pair.groupValues[2],
    )
  }

  @Test
  fun `rememberSaveable in ARG position converts with the value left on the stack`() {
    val text = manifestText()
    assertTrue(
      "SaveableArgHost must be covered; manifest: $text",
      Regex("\"key\": \"demo\\.SaveableArgHost\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    assertTrue(
      "the stream must carry the 2-param overload id $rememberSaveable2ExitId (this stub's only-init " +
        "call resolves to the 1.11 2-param overload)",
      text.contains(rememberSaveable2ExitId.toString()),
    )
  }

  @Test
  fun `a remembered value works as a chain receiver`() {
    val text = manifestText()
    assertTrue(
      "ChainHost must be covered — `remember { X() }.member` rides the same value-position ops",
      Regex("\"key\": \"demo\\.ChainHost\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
  }

  @Test
  fun `the keyed remember overload converts through op-36 with the key pushed after the factory`() {
    val text = manifestText()
    assertTrue(
      "KeyedHost must be covered — op-36 models key-driven re-init; manifest: $text",
      Regex("\"key\": \"demo\\.KeyedHost\\(kotlin\\.Int\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    val stream = Regex("\\{[^{]*\"funKey\": ${"demo.KeyedHost(kotlin.Int)".hashCode()}.*?\\}", RegexOption.DOT_MATCHES_ALL)
      .find(text)?.value ?: error("no stream for KeyedHost in $text")
    // The op-36 shape: the key (an enclosing-param forward, OP_LOAD_PARAM 8) pushes after the factory,
    // then [36, 1, slot]: key count 1.
    assertTrue(
      "the stream must carry the keyed binding [36, 1, slot]; stream: $stream",
      Regex("36, 1, \\d+").containsMatchIn(stream),
    )
    assertTrue(
      "the key must ride the param forward (OP_LOAD_PARAM) BEFORE op-36; stream: $stream",
      Regex("8, 0[^\\d].*36, 1", RegexOption.DOT_MATCHES_ALL).containsMatchIn(stream),
    )
  }

  @Test
  fun `the promoter's enum-saver shape converts with the saver threaded, never masked`() {
    val text = manifestText()
    assertTrue(
      "PromotedHost must be covered — masking the promoter's saver would downgrade the reloaded body's " +
        "enum state to autoSaver (codec-dropped); manifest: $text",
      Regex("\"key\": \"demo\\.PromotedHost\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    val stream = Regex("\\{[^{]*\"funKey\": ${"demo.PromotedHost()".hashCode()}.*?\\}", RegexOption.DOT_MATCHES_ALL)
      .find(text)?.value ?: error("no stream for PromotedHost in $text")
    assertTrue(
      "the per-enum saver bundle must ride op-13 ([13, $moodSaverBundleId, 0]); stream: $stream",
      Regex("13, $moodSaverBundleId, 0").containsMatchIn(stream),
    )
    assertTrue(
      "the saver-carrying op-14 form must be used ([14, $rememberSaveableHsaverExitId, 2]); stream: $stream",
      Regex("14, $rememberSaveableHsaverExitId, 2").containsMatchIn(stream),
    )
  }

  @Test
  fun `keyed rememberSaveable converts with its keys threaded, never dropped`() {
    val text = manifestText()
    assertTrue(
      "KeyedSaveableHost must be covered; manifest: $text",
      Regex("\"key\": \"demo\\.KeyedSaveableHost\\(kotlin\\.Int\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    // The key rides the `inputs` list (op-35) ahead of `init`, into the arg-carrying op-14 of the 2-param overload.
    val id = "androidx.compose.runtime.saveable.rememberSaveable(kotlin.Array,kotlin.Function0)".hashCode()
    assertTrue(
      "the key must reach the invoker as the inputs list; manifest: $text",
      Regex("8, 0, 35, 1, [^\\]]*14, $id, 2").containsMatchIn(text),
    )
  }
}
