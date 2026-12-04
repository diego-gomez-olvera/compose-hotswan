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
package com.skydoves.compose.hotswan.interpreter.compiler

import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.Opcodes
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.jetbrains.org.objectweb.asm.tree.FieldInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The real-constructor invoker's positional-prefix arity ladder (`buildCtorInvokerLambda`).
 *
 * ### Why this is a crash class rather than a coverage one
 * The op-13 runtime hands a registered invoker exactly `argCount` elements (`OpStreamInterpreter.runOps`:
 * `val args = Array<Any?>(argCount) { stack[base + it] }`). A full-arity invoker that indexes
 * `args[0 until declared]` with no `args.size` discriminator would index past the end of that array the first
 * time a stream omits a defaulted ctor argument, and throw at first render, on a device, after a green install.
 * The ladder is therefore a prerequisite for the producer emitting such calls.
 *
 * ### What each assertion is worth
 *  - the ladder exists: an `args.size` (ARRAYLENGTH) discriminator plus one branch per legal prefix, so a short
 *    `argCount` selects a shorter ctor call instead of running off the array;
 *  - the short branch routes through the callee's own defaults: the emitted branch calls the synthetic
 *    `<init>(..., int, DefaultConstructorMarker)` bridge. This is the load-bearing one: it shows the backend
 *    lowers an [org.jetbrains.kotlin.ir.expressions.IrConstructorCall] with unset argument slots (the shape
 *    FIR2IR produces for a source call omitting a defaulted arg) rather than failing on it, which cannot be
 *    established by reading the IR builder;
 *  - a non-defaulted ctor is untouched: no discriminator at all, so existing streams keep the same emission
 *    byte-for-byte;
 *  - the full-arity tail is unconditional: the last statement is still the plain full call, so a non-contract
 *    `argCount` fails loudly instead of silently mis-constructing.
 *
 * Same two-stage real-K2 harness as [AutoRegistrationTest]; the invoker is located by ASM rather than by a
 * constant probe because what is under test is the control flow, not an id.
 */
class CtorArityLadderTest {

  @get:Rule val tmp = TemporaryFolder()

  /** Minimal runtime: the [AutoRegistrationTest] set (the sentinel included: it arms the mid-omission tree). */
  private val runtimeSources = mapOf(
    "Runtime.kt" to """
      package com.skydoves.compose.hotswan.reload
      annotation class ComposableThunk
      annotation class HotSwanExitRegistrarFn
      object HotSwanDefaultOmitted
    """,
    "Composer.kt" to """
      package androidx.compose.runtime
      interface Composer
      annotation class Composable
      annotation class Stable
      annotation class Immutable
    """,
    "Registry.kt" to """
      package com.skydoves.compose.hotswan.reload
      import androidx.compose.runtime.Composer
      object HotSwanExitRegistry {
        fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Unit) {}
        fun registerContent(id: Int, invoker: (Array<Any?>, (Composer, Int) -> Unit, Composer, Int) -> Unit) {}
      }
      object HotSwanFunctionRegistry {
        fun register(id: Int, fn: (Array<Any?>) -> Any?) {}
      }
      object HotSwanGetterRegistry {
        fun register(id: Int, getter: (Any?) -> Any?) {}
      }
    """,
  )

  /**
   * The app module. Both classes are module-local by design: on the JVM a `.class` dependency hides default
   * expressions, so a classpath ctor's defaults are invisible to [ComposableThunkInjector] and it correctly
   * degrades to the full-arity tail. The KN klib leg (the only leg that consumes op-streams) serializes them,
   * which is the shape this fixture reproduces.
   */
  private val appSource = "Screen.kt" to """
    package demo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    import androidx.compose.runtime.Immutable

    // requiredCount = 1, declared = 3 → prefix branches for k = 1, 2 and the full-arity tail. Two defaulted
    // params (within MAX_SENTINEL_MASKABLE_DEFAULTED) also arm the sentinel-masked mid-omission tree.
    @Immutable class Style(val size: Int, val weight: Int = 400, val color: Int = 0)
    // requiredCount = declared = 2 → NO discriminator; the pre-ladder emission, byte-for-byte.
    @Immutable class Plain(val a: Int, val b: Int)

    @Composable
    fun Screen(`${'$'}composer`: Composer) {
      Style(12)
      Plain(1, 2)
    }
  """

  private val styleCtorId = "demo.Style.<init>(kotlin.Int,kotlin.Int,kotlin.Int)".hashCode()
  private val plainCtorId = "demo.Plain.<init>(kotlin.Int,kotlin.Int)".hashCode()

  private fun compileApp(): K2PluginCompiler.Result =
    K2PluginCompiler.compile(
      workDir = tmp.newFolder("ctor-ladder-app"),
      moduleName = "app-ui",
      sources = runtimeSources + appSource,
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )

  private fun asmNode(bytes: ByteArray): ClassNode =
    ClassNode().also { ClassReader(bytes).accept(it, 0) }

  /** Big-endian 4-byte `CONSTANT_Integer` probe (the shared id-contract technique). */
  private fun containsIntConstant(text: String, value: Int): Boolean {
    val bytes = byteArrayOf(
      (value ushr 24).toByte(),
      (value ushr 16).toByte(),
      (value ushr 8).toByte(),
      value.toByte(),
    )
    return text.contains(String(bytes, Charsets.ISO_8859_1))
  }

  /**
   * The generated `(Array<Any?>) -> Any?` invoker for [ownerInternalName], wherever the backend chose to put its
   * body (an indy target, a synthetic `invoke`, the registrar itself). Located by what it does (it constructs
   * that class) and by the one signature feature that separates it from the user body which constructs the same
   * class (`demo.ScreenKt.Screen`): the `args` array it is handed. Identifying it structurally rather than by
   * name means a lambda-lowering change cannot silently empty the probe.
   */
  private fun ctorInvokerMethods(r: K2PluginCompiler.Result, ownerInternalName: String): List<MethodNode> =
    r.emittedClassInternalNames()
      .filterNot { it == ownerInternalName } // the class's own `<init>`/`copy` are not invokers
      .mapNotNull { r.bytesOf(it) }
      .flatMap { asmNode(it).methods }
      .filter { m -> m.desc.contains("[Ljava/lang/Object;") } // takes `args`: the invoker ABI
      .filter { m ->
        m.instructions.any { insn ->
          insn is MethodInsnNode && insn.opcode == Opcodes.INVOKESPECIAL &&
            insn.owner == ownerInternalName && insn.name == "<init>"
        }
      }

  private fun MethodNode.arrayLengthCount(): Int =
    instructions.count { it.opcode == Opcodes.ARRAYLENGTH }

  private fun MethodNode.ctorDescriptors(owner: String): List<String> =
    instructions.filterIsInstance<MethodInsnNode>()
      .filter { it.opcode == Opcodes.INVOKESPECIAL && it.owner == owner && it.name == "<init>" }
      .map { it.desc }

  @Test fun `a defaulted ctor invoker carries the args-size prefix ladder and a default-bridge short branch`() {
    val app = compileApp()
    assertTrue("app compile must succeed: ${app.errors}", app.exitOk)

    // The registration itself must still happen under the unchanged full-declared-token id: a short call reuses
    // this registration rather than opening an id space the producer would have to mirror.
    val text = app.emittedClassInternalNames().mapNotNull { app.bytesOf(it) }
      .joinToString("\n") { String(it, Charsets.ISO_8859_1) }
    assertTrue("the defaulted ctor must be registered", containsIntConstant(text, styleCtorId))

    val invokers = ctorInvokerMethods(app, "demo/Style")
    assertEquals("exactly one generated invoker must construct demo.Style", 1, invokers.size)
    val invoker = invokers.single()

    // The arity discriminator. `args.size` compiles to ARRAYLENGTH; requiredCount = 1 and declared = 3 means two
    // prefix branches (k = 1, 2), so two length tests guard the short calls.
    assertEquals(
      "the invoker must test `args.size` once per legal short prefix (k = 1, 2)",
      2,
      invoker.arrayLengthCount(),
    )

    // The load-bearing check: a short branch reaches the callee's own defaults through the synthetic
    // `<init>(..., int mask, DefaultConstructorMarker)` bridge, which shows the backend really lowers an
    // IrConstructorCall with unset slots.
    val descs = invoker.ctorDescriptors("demo/Style")
    assertTrue(
      "a short branch must route through the synthetic default-argument ctor bridge; saw $descs",
      descs.any { it.endsWith("ILkotlin/jvm/internal/DefaultConstructorMarker;)V") },
    )
    // ...and the full-arity call must still be emitted: it is the unconditional tail, so a non-contract argCount
    // fails loudly (an index bound) instead of silently constructing a half-defaulted value.
    assertTrue(
      "the unconditional full-arity tail `Style(III)` must survive; saw $descs",
      descs.contains("(III)V"),
    )
    // The sentinel-masked mid-omission tree must arm for constructors too (two defaulted params, within
    // MAX_SENTINEL_MASKABLE_DEFAULTED), so `Style(size, color = ...)` (a supplied arg after an omitted one) is
    // served by the same registration rather than needing an omitted-slot id.
    assertTrue(
      "the ctor invoker must test `args[i] === HotSwanDefaultOmitted` (the sentinel-masked mid-omission tree)",
      invoker.instructions.filterIsInstance<FieldInsnNode>().any {
        it.owner == "com/skydoves/compose/hotswan/reload/HotSwanDefaultOmitted"
      },
    )
  }

  @Test fun `a ctor with no defaulted params keeps the pre-ladder full-arity emission`() {
    val app = compileApp()
    assertTrue("app compile must succeed: ${app.errors}", app.exitOk)

    val text = app.emittedClassInternalNames().mapNotNull { app.bytesOf(it) }
      .joinToString("\n") { String(it, Charsets.ISO_8859_1) }
    assertTrue("the non-defaulted ctor must be registered", containsIntConstant(text, plainCtorId))

    val invoker = ctorInvokerMethods(app, "demo/Plain").single()
    // requiredCount == declared, so the ladder degenerates to its unconditional tail: no length test at all.
    // This is the no-regression half.
    assertEquals(
      "a ctor with no omittable tail must emit no `args.size` discriminator",
      0,
      invoker.arrayLengthCount(),
    )
    val descs = invoker.ctorDescriptors("demo/Plain")
    assertEquals("exactly the one full-arity ctor call", listOf("(II)V"), descs)
    assertFalse(
      "and no default-argument bridge (there is no default to run)",
      descs.any { it.contains("DefaultConstructorMarker") },
    )
  }
}
