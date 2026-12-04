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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A `return` is dropped by both statement grammars only as the implicit tail: the last statement of its body, aimed at
 * the body's own function. Anywhere else it exits early: aimed at the frame's own function in a Unit frame it rides
 * op-51, which ends the frame (the runtime closes each group on the way out, `EarlyReturnOpsTest`); any other refuses
 * as `EARLY_RETURN`, because dropping it would run what the compiled body skips. Real Compose plugin; the
 * composable-conditional twin is pinned in `OpStreamProducerComposableIfGoldenTest`.
 */
class OpStreamProducerEarlyReturnGoldenTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.key

    @Composable fun Label(text: String) { }
    @Composable fun Clickable(onClick: () -> Unit) { }
    @Composable fun Effect(key: Any?, block: suspend () -> Unit) { }

    @Composable fun ArmReturnHost(enabled: Boolean, onSelect: (String) -> Unit) {
      Clickable(onClick = { if (!enabled) return@Clickable; onSelect("x") })
    }
    @Composable fun EffectArmReturnHost(ready: Boolean, onDone: () -> Unit) {
      Effect(1) { if (!ready) return@Effect; onDone() }
    }
    @Composable fun LambdaMidReturnHost(onA: () -> Unit, onB: () -> Unit) {
      Clickable(onClick = { onA(); return@Clickable; onB() })
    }
    @Composable fun LambdaTailReturnHost(onA: () -> Unit) {
      Clickable(onClick = { onA(); return@Clickable })
    }
    @Composable fun MidReturnHost(a: String) { Label(a); return; Label("dead") }
    @Composable fun TailReturnHost(a: String) { Label(a); return }
    @Composable fun ElvisReturnHost(s: String?) { val t = s ?: return; Label(t) }
    @Composable fun KeyNonLocalReturnHost(a: String) { key(a) { Label(a); return }; Label("after") }
    @Composable fun KeyMidReturnHost(a: String) { key(a) { Label(a); return@key; Label("dead") } }
    @Composable fun KeyTailHost(a: String) { key(a) { Label(a) } }
    @Composable inline fun Wrap(content: @Composable () -> Unit) { content() }
    @Composable fun WrapNonLocalReturnHost(a: String) { Wrap { Label(a); return }; Label("after") }
    @Composable fun WrapTailHost(a: String) { Wrap { Label(a) } }
    @Composable fun ClickableN(onClick: () -> Unit, n: Int) { }
    @Composable fun LambdaInFailingCallHost(onA: () -> Unit) {
      ClickableN(onClick = { onA(); return@ClickableN }, n = try { 1 } catch (e: Exception) { 2 })
    }
    @Composable fun KeyExitIfHost(a: String) { key(a) { Label(a); if (a.isEmpty()) return }; Label("after") }
    @Composable fun Holder(content: @Composable () -> Unit) { content() }
    @Composable fun ContentExitHost(a: String, show: Boolean) {
      Holder { Label(a); if (!show) return@Holder; Label("more") }
      Label("after")
    }
    @Composable fun ValueExitHost(s: String?): String { val t = s ?: return "none"; return t }
    @Composable fun ForEachContinueHost(items: List<String>) { items.forEach { if (it.isEmpty()) return@forEach; Label(it) } }
    @Composable fun ReturnCallHost(c: Boolean, onA: () -> Unit) { if (c) return onA(); Label("x") }
    @Composable fun AnyValueHost(c: Boolean): Any { if (c) return Unit; return "v" }
    @Composable fun KeyArmReturnHost(a: String, c: Boolean) { key(a) { if (c) { Label(a); return@key }; Label("more") } }
    @Composable fun ExitCondFailsHost() { if (try { true } catch (e: Exception) { false }) return; Label("x") }
    @Composable fun ExitAfterTryHost(c: Boolean) {
      if (c) { val x = try { 1 } catch (e: Exception) { 2 }; Label(x.toString()); return }
      Label("after")
    }
  """

  private class Compiled(val manifest: ComposeSlotShapeOracle.Manifest, val exclusions: String)

  private fun compiled(): Compiled {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("early-return"),
      moduleName = "pre-early-return",
      sources = mapOf("Screen.kt" to fixture),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    return Compiled(ComposeSlotShapeOracle.parseManifest(r.opStreamManifest), r.producerExclusions.readText())
  }

  private fun key(host: String, paramSig: String): Int = "demo.$host($paramSig)".hashCode()

  /** Every opcode of [stream] and of every sub-stream in its pool, decoded by width so an operand is never read as one. */
  private fun opcodes(stream: ComposeSlotShapeOracle.OpStreamJson): List<Int> {
    val out = ArrayList<Int>()
    var i = 0
    while (i < stream.ops.size) {
      out += stream.ops[i]
      i += ComposeSlotShapeOracle.opWidth(stream.ops, i) ?: error("unknown opcode ${stream.ops[i]} in ${stream.ops.toList()}")
    }
    for (idx in 0 until 256) stream.nested(idx)?.let { out += opcodes(it) }
    return out
  }

  private fun reasonOf(exclusions: String, host: String): String? =
    Regex("\"key\": \"demo\\.$host\\([^\"]*\\)\",\\s*\"fqName\": \"[^\"]*\",\\s*\"reason\": \"([A-Z_]+)\"")
      .find(exclusions)?.groupValues?.get(1)

  private val label = "demo.Label(kotlin.String)".hashCode()
  private val clickable = "demo.Clickable(kotlin.Function0)".hashCode()
  private val effect = "demo.Effect(kotlin.Any,kotlin.coroutines.SuspendFunction0)".hashCode()
  private val holder = "demo.Holder(kotlin.Function2)".hashCode()
  private val isEmpty = "kotlin.text.isEmpty(kotlin.CharSequence)".hashCode()
  private val keyGroup = "HotSwanKeyed|0".hashCode()

  private fun stream(c: Compiled, host: String, sig: String) =
    c.manifest.streams[key(host, sig)] ?: error("$host is not covered:\n${c.exclusions}")

  @Test
  fun `a data lambda's early return ends the lambda through op-51`() {
    val c = compiled()
    val arm = stream(c, "ArmReturnHost", "kotlin.Boolean,kotlin.Function1")
    assertEquals(listOf(8, 0, 8, 1, 47, 0, 0, 2, 9, clickable, 1), arm.ops.toList())
    assertEquals(
      "`{ if (!enabled) return@Clickable; onSelect(\"x\") }`: the exit arm ends the lambda, and the call runs only past it",
      listOf(8, 0, 21, 22, 0, 1, 44, 8, 1, 7, 2, 50, 1, 44),
      arm.nested(0)?.ops?.toList(),
    )
    assertEquals(listOf(51), arm.nested(0)?.nested(0)?.ops?.toList())
    assertEquals(listOf(25), arm.nested(0)?.nested(1)?.ops?.toList())
    val effectBody = stream(c, "EffectArmReturnHost", "kotlin.Boolean,kotlin.Function0")
    assertEquals(listOf(7, 1, 8, 0, 8, 1, 42, 0, 0, 2, 9, effect, 2), effectBody.ops.toList())
    assertEquals(listOf(8, 0, 21, 22, 0, 1, 44, 8, 1, 50, 0, 44), effectBody.nested(0)?.ops?.toList())
    assertEquals(listOf(51), effectBody.nested(0)?.nested(0)?.ops?.toList())
    assertEquals(
      "`{ onA(); return@Clickable; onB() }`: the lambda ends at the return, and the unreachable `onB()` is not emitted",
      listOf(8, 0, 50, 0, 44, 51),
      stream(c, "LambdaMidReturnHost", "kotlin.Function0,kotlin.Function0").nested(0)?.ops?.toList(),
    )
  }

  @Test
  fun `a composable body's early return ends the body through op-51`() {
    val c = compiled()
    assertEquals(
      "`Label(a); return; Label(\"dead\")`: the body ends at the return",
      listOf(8, 0, 9, label, 1, 51),
      stream(c, "MidReturnHost", "kotlin.String").ops.toList(),
    )
    val elvis = stream(c, "ElvisReturnHost", "kotlin.String")
    assertEquals("`val t = s ?: return`: op-26's fallback exits", listOf(8, 0, 26, 0, 15, 0, 16, 0, 9, label, 1), elvis.ops.toList())
    assertEquals(listOf(51), elvis.nested(0)?.ops?.toList())
    val keyed = stream(c, "KeyExitIfHost", "kotlin.String")
    assertEquals(
      "`key(a) { Label(a); if (a.isEmpty()) return }`: the exit sits in an arm, so the movable group's end still follows",
      listOf(8, 0, 31, keyGroup, 8, 0, 9, label, 1, 8, 0, 13, isEmpty, 1, 22, 0, 1, 44, 32, 4, label, 1, 2),
      keyed.ops.toList(),
    )
    assertEquals(listOf(51), keyed.nested(0)?.ops?.toList())
    val content = stream(c, "ContentExitHost", "kotlin.String,kotlin.Boolean")
    assertEquals("the body goes on after the content lambda", listOf(6, holder, 0, 4, label, 1, 1), content.ops.toList())
    assertEquals(
      "`if (!show) return@Holder` ends the content lambda's own frame",
      listOf(8, 0, 9, label, 1, 8, 1, 21, 22, 0, 1, 44, 4, label, 1, 2),
      content.nested(0)?.ops?.toList(),
    )
    assertEquals(listOf(51), content.nested(0)?.nested(0)?.ops?.toList())
  }

  @Test
  fun `a return op-51 cannot carry refuses, named as such`() {
    val c = compiled()
    for ((host, sig) in listOf(
      "ForEachContinueHost" to "kotlin.collections.List", // `return@forEach` is a continue, not an exit of the body
      "KeyMidReturnHost" to "kotlin.String", // `return@key` leaves the key block only
      "KeyNonLocalReturnHost" to "kotlin.String", // a direct `return` in a key block: the group's end would follow it
      "WrapNonLocalReturnHost" to "kotlin.String", // from inline content it leaves the enclosing function
      "ValueExitHost" to "kotlin.String", // a body that returns a value
      "AnyValueHost" to "kotlin.Boolean", // the same, though the returned value is `Unit`
      "ReturnCallHost" to "kotlin.Boolean,kotlin.Function0", // `return onA()` would drop the call it returns
      "KeyArmReturnHost" to "kotlin.String,kotlin.Boolean", // `return@key` ending an arm leaves the key block only
    )) {
      assertTrue("$host must not be covered", c.manifest.streams[key(host, sig)] == null)
      assertEquals("$host's record names the early return; ${c.exclusions}", "EARLY_RETURN", reasonOf(c.exclusions, host))
    }
  }

  @Test
  fun `a lambda's own return does not make the statement around it an early exit`() {
    val c = compiled()
    assertEquals(
      "LambdaInFailingCallHost refuses on its `try` argument, not on the lambda's own return; ${c.exclusions}",
      "ARG_UNSUPPORTED",
      reasonOf(c.exclusions, "LambdaInFailingCallHost"),
    )
  }

  @Test
  fun `a statement that fails elsewhere is not blamed on the exit it carries`() {
    val c = compiled()
    // The arm's own `val x = try …` names itself; an `if` whose condition fails leaves no inner note, so only the
    // classifier's own check keeps the op-51 return it carries from taking the blame.
    assertEquals("TRY_CATCH", reasonOf(c.exclusions, "ExitAfterTryHost"))
    assertEquals("CONDITIONAL_UNSUPPORTED", reasonOf(c.exclusions, "ExitCondFailsHost"))
  }

  @Test
  fun `a trailing return is still the implicit tail`() {
    val c = compiled()
    val lambda = stream(c, "LambdaTailReturnHost", "kotlin.Function0")
    assertEquals("`{ onA(); return@Clickable }` is data with no exit", listOf(8, 0, 50, 0, 44), lambda.nested(0)?.ops?.toList())
    assertEquals("`Label(a); return` is Label alone", listOf(8, 9), opcodes(stream(c, "TailReturnHost", "kotlin.String")))
    assertEquals(
      "`key(a) { Label(a) }` is a movable group around Label",
      listOf(8, 31, 8, 9, 32),
      opcodes(stream(c, "KeyTailHost", "kotlin.String")),
    )
    assertTrue(
      "`Wrap { Label(a) }` converts, so its non-local twin refuses for the return alone:\n${c.exclusions}",
      c.manifest.streams[key("WrapTailHost", "kotlin.String")] != null,
    )
  }
}
