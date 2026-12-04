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

import org.jetbrains.kotlin.config.JvmTarget
import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.Opcodes
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * **A `new` anywhere in a constructor must never break the user's build.**
 *
 * ## The hazard
 *
 * `copyConstructorsAsStaticHelpers` moves `init{}` blocks and field initialisers into a static
 * `hotswanInit`, re-emitting the class's non-`Any` super-`<init>` delegation onto an Unsafe-allocated
 * carrier. kotlinc's `UninitializedStoresProcessor` rejects a method that holds both that carrier
 * `<init>` and any `NEW`:
 *
 * ```
 * CompilationException: Back-end (JVM) Internal error: Couldn't transform method node: hotswanInit
 *   … INVOKESPECIAL demo/Base.<init>(I)V: Expected value generated with NEW
 * ```
 *
 * Most such `NEW`s exist only after lowering: an inlined `map {}`, `require`, `mutableListOf()`,
 * `0..n`, a captured `var`, a JVM 1.8 string template (#33). An IR predicate refused the
 * explicit `IrConstructorCall`s and missed all of these, so the backend threw past `ClassSplitter`'s
 * own `try/catch` and the user's build failed.
 *
 * ## The fix this pins
 *
 * On JVM the delegation lives alone in `hotswanInit$super(self, args…)`. `hotswanInit` evaluates the
 * arguments and calls it, so no method holds both a carrier `<init>` and a `NEW`, whatever lowering
 * adds. [assertSplit] checks that invariant on the emitted bytecode for every case.
 *
 * ## Non-vacuity
 *
 * With `-Dhotswan.test.splitSuperDelegation=false` the inline-lowered cases throw out of the backend
 * and the explicit-`new` cases are refused (no sibling), so every case below goes red.
 */
class CtorHelperUninitializedStoresTest {

  @get:Rule val tmp = TemporaryFolder()

  private val interpreterStub = """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? = null
    }
  """.trimIndent()

  /** Compile [source]; fails loudly if the backend threw, the build break this file guards. */
  private fun compile(
    label: String,
    source: String,
    jvmTarget: JvmTarget = JvmTarget.JVM_17,
  ): InProcessKotlinCompiler.Result {
    val r = try {
      InProcessKotlinCompiler.compile(
        workDir = tmp.newFolder(label.filter { it.isLetterOrDigit() }),
        sources = mapOf("Interpreter.kt" to interpreterStub, "Demo.kt" to source.trimIndent()),
        jvmTarget = jvmTarget,
      )
    } catch (t: Throwable) {
      val chain = generateSequence(t) { it.cause }.mapNotNull { it.message }.joinToString(" | ")
      throw AssertionError("$label: the JVM backend threw, so HotSwan broke the user's BUILD: $chain", t)
    }
    assertTrue("$label must compile: ${r.messages}", r.success)
    assertEquals("$label must report no ERROR", emptyList<String>(), r.messages.filter { it.startsWith("ERROR") })
    return r
  }

  private fun methodsOf(r: InProcessKotlinCompiler.Result, internalName: String): List<MethodNode> {
    val bytes = r.bytesOf(internalName)
    assertNotNull("$internalName was not emitted: ${r.emittedClassInternalNames()}", bytes)
    return ClassNode().also { ClassReader(bytes!!).accept(it, 0) }.methods
  }

  private fun MethodNode.superInits(superOwner: String): List<MethodInsnNode> =
    instructions.filterIsInstance<MethodInsnNode>()
      .filter { it.opcode == Opcodes.INVOKESPECIAL && it.owner == superOwner && it.name == "<init>" }

  private fun MethodNode.news(): Int = instructions.count { it.opcode == Opcodes.NEW }

  /**
   * [sub] got a sibling, and its helpers are split: the carrier `super.<init>` appears only in
   * `hotswanInit$super`, which allocates nothing, and every `hotswanInit` calls it before its first
   * field store (Kotlin runs the super constructor before this class's initialisers).
   */
  private fun assertSplit(r: InProcessKotlinCompiler.Result, sub: String, superOwner: String) {
    val methods = methodsOf(r, "${sub}_INTERP")
    val superFns = methods.filter { it.name.startsWith("hotswanInit\$super") }
    assertEquals("one hotswanInit\$super on $sub: ${methods.map { it.name }}", 1, superFns.size)
    val superFn = superFns.single()
    assertEquals("hotswanInit\$super holds exactly the delegation", 1, superFn.superInits(superOwner).size)
    assertEquals("hotswanInit\$super allocates nothing", 0, superFn.news())
    // `hotswanInit` and its value-class mangled forms; not `hotswanInit$lambda$0` and the like.
    val helpers = methods.filter { it.name == "hotswanInit" || it.name.startsWith("hotswanInit-") }
    assertTrue("$sub has hotswanInit helpers: ${methods.map { it.name }}", helpers.isNotEmpty())
    for (h in helpers) {
      assertEquals("${h.name}${h.desc} must not hold the carrier <init>", 0, h.superInits(superOwner).size)
      val insns = h.instructions.toArray()
      val call = insns.indexOfFirst { it is MethodInsnNode && it.name == superFn.name && it.opcode == Opcodes.INVOKESTATIC }
      assertTrue("${h.name}${h.desc} calls ${superFn.name}", call >= 0)
      val firstStore = insns.indexOfFirst { it.opcode == Opcodes.PUTFIELD }
      assertTrue("${h.name}${h.desc}: super runs before the first field store", firstStore == -1 || call < firstStore)
    }
  }

  // ── explicit `new`s, which the old predicate refused: they now compile WITH a sibling ─────────

  @Test
  fun `case 1 - a new inside an init block on a user super chain keeps its sibling`() {
    val r = compile(
      "case1",
      """
      package demo
      open class Cb(val n: Int)
      open class Base(val cfg: Int)
      class Sub(c: Int) : Base(c) { var v = 0; init { val cb = Cb(7); v = cb.n } }
      """,
    )
    assertSplit(r, "demo/Sub", "demo/Base")
  }

  @Test
  fun `case 2 - a throw inside an init block keeps its sibling`() {
    val r = compile(
      "case2",
      """
      package demo
      open class Base(val cfg: Int)
      class Sub(c: Int) : Base(c) { var v = 0; init { if (c < 0) throw IllegalStateException("neg"); v = c } }
      """,
    )
    assertSplit(r, "demo/Sub", "demo/Base")
  }

  @Test
  fun `case 3 - a new in a field initialiser keeps its sibling`() {
    val r = compile(
      "case3",
      """
      package demo
      open class Cb(val n: Int)
      open class Base(val cfg: Int)
      class Sub(c: Int) : Base(c) { val holder = Cb(7); var v = holder.n }
      """,
    )
    assertSplit(r, "demo/Sub", "demo/Base")
  }

  @Test
  fun `case 4 - an Any-super class has no delegation to split`() {
    val r = compile(
      "case4",
      """
      package demo
      open class Cb(val n: Int)
      class Sub(c: Int) { var v = 0; init { val cb = Cb(7); v = cb.n } }
      """,
    )
    val names = methodsOf(r, "demo/Sub_INTERP").map { it.name }
    assertTrue("an Any super keeps its plain helper: $names", "hotswanInit" in names)
    assertTrue("and gets no hotswanInit\$super: $names", names.none { it.startsWith("hotswanInit\$super") })
  }

  @Test
  fun `case 5 - a user super chain with no construction is split the same way`() {
    val r = compile(
      "case5",
      """
      package demo
      open class Base(val cfg: Int)
      class Sub(c: Int) : Base(c) { var v = 0; init { v = c + 1 } }
      """,
    )
    assertSplit(r, "demo/Sub", "demo/Base")
  }

  @Test
  fun `case 6 - a new in the delegation's own arguments is evaluated in hotswanInit`() {
    val r = compile(
      "case6",
      """
      package demo
      open class Cb(val n: Int)
      open class Base(val cfg: Cb)
      class Sub(c: Int) : Base(Cb(c)) { var v = 0; init { v = c } }
      """,
    )
    assertSplit(r, "demo/Sub", "demo/Base")
  }

  // ── `new`s that only exist after lowering (#33): these crashed the backend ───────

  @Test
  fun `case 7 - the reported shape, an inlined map in a vararg super call, compiles`() {
    val r = compile(
      "case7",
      """
      package demo
      open class PreviewParameters<T>(val values: Sequence<T>) {
        constructor(vararg values: T) : this(values.asSequence())
      }
      data class Player(val name: String, val size: Int)
      data class PlayerCard(val players: List<Player>)
      private val baseCard = PlayerCard(listOf(Player("a", 1), Player("b", 1)))
      class PlayerCardParams :
        PreviewParameters<PlayerCard>(baseCard, baseCard.copy(players = baseCard.players.map { it.copy(size = 2) }))
      """,
    )
    assertSplit(r, "demo/PlayerCardParams", "demo/PreviewParameters")
  }

  @Test
  fun `case 8 - every lowering-only new compiles with a split sibling`() {
    val members = linkedMapOf(
      "mutableListOf" to "val items = mutableListOf<Int>()",
      "require" to "init { require(c > 0) }",
      "requireNotNull" to "val nn = requireNotNull(cfg as Int?)",
      "error" to "init { if (c < 0) error(\"neg\") }",
      "filter" to "val xs = listOf(1, 2).filter { it > c }",
      "rangeTo" to "val r = 0..c",
      "buildString" to "val s = buildString { append(c) }",
      "capturedVar" to "var k = 0\ninit { var n = 0; val f = { n += 1 }; f(); k = n }",
      "localFunCapture" to "var k = 0\ninit { var n = 0; fun inc() { n++ }; inc(); k = n }",
    )
    for ((label, member) in members) {
      val r = compile(
        "case8$label",
        """
        package demo
        open class Base(val cfg: Int)
        class Sub(c: Int) : Base(c) {
          $member
        }
        """,
      )
      assertSplit(r, "demo/Sub", "demo/Base")
    }
  }

  @Test
  fun `case 9 - a JVM 1_8 string template in the super call compiles`() {
    // JVM 1.8 lowers a template to `new StringBuilder()`; 9+ uses invokedynamic and allocates nothing.
    val r = compile(
      "case9",
      """
      package demo
      open class Base(val tag: String)
      class Sub(c: Int) : Base("tag_${'$'}c") { val label = "v=${'$'}c" }
      """,
      jvmTarget = JvmTarget.JVM_1_8,
    )
    assertSplit(r, "demo/Sub", "demo/Base")
  }
}
