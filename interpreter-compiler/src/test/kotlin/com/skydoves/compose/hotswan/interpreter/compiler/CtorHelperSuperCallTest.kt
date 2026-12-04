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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Super calls in the ctor-helper copy path.
 *
 * `copyConstructorsAsStaticHelpers` moves `init { }` blocks and non-ctor-param field initialisers into a static
 * `hotswanInit` on an `Any`-extending `_INTERP` sibling, through `CtorHelperTransformer`. A `super.foo()` that
 * survives the copy untouched is not a verifier error: K2's post-extension `SyntheticAccessorLowering` rescues
 * the orphaned super call by synthesising `access$setup$s<hash>(Ldemo/Sub;)V` on the user class and rewriting
 * the sibling's call to `INVOKESTATIC` that. Within one build that links and runs.
 *
 * (A `VerifyError: Bad operand type when invoking <init>` from the helper is a different, deliberate shape: the
 * ctor helper re-emits its super `<init>` delegation on the Unsafe-allocated carrier, which the interpreter
 * redirects at `StackInterpreter.invokeWithReceiver`. A fixture with no super call at all produces the same
 * `VerifyError`, so it says nothing about super calls.)
 *
 * ## The real hazard is a reload
 *
 * The accessor is emitted only into a build whose source already contained the super call. A reload that
 * introduces one (a very common structural edit) would ship a `hotswanInit` calling a method the installed user
 * class does not have. [`the accessors a reload needs must already exist in the installed class`] compiles the
 * before/after pair and resolves the after's call targets against the before's real `.class`.
 *
 * The ctor-helper copy uses `copyMethodsToSibling`'s own `superCallRewriter`
 * (`DispatchBodyBuilder.buildSuperDispatchExpression`), so the call becomes a `super#<owner>#<name><desc>`
 * dispatch, resolved at runtime against the loaded class, with nothing needing to be baked into the APK in
 * advance.
 *
 * ## ...but the fold must decline where the key would not resolve
 *
 * Not folding is itself a working strategy, because kotlinc's rescue accessor is mangling-correct where we are
 * not: `access$getSecret$test$s...` for an `internal` accessor, `access$make-I4z7-u8$s...` for a
 * value-class-returning function. Folding those replaces a call that works with a `super#` key that resolves on
 * neither leg. See [`a callee whose real JVM name is mangled is not folded, and keeps kotlinc's rescue`] and its
 * counterpart; `JvmDescriptors.superDispatchKeyResolves` is the predicate.
 */
class CtorHelperSuperCallTest {

  @get:Rule val tmp = TemporaryFolder()

  private val interpreterStub = """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? = null
    }
  """.trimIndent()

  private fun compile(dir: String, source: String): InProcessKotlinCompiler.Result {
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder(dir),
      sources = mapOf("Interpreter.kt" to interpreterStub, "Demo.kt" to source.trimIndent()),
    )
    // Assert on the messages as well as the exit code, so a fixture typo surfaces as its frontend ERROR rather
    // than as a confusing "... was not emitted".
    assertTrue("compile of $dir must succeed: ${r.messages}", r.success)
    assertEquals(
      "compile of $dir must report no ERROR",
      emptyList<String>(),
      r.messages.filter { it.startsWith("ERROR") },
    )
    return r
  }

  // ── bytecode readers (shaded ASM, already on this module's test classpath) ──

  private fun visit(
    r: InProcessKotlinCompiler.Result,
    internalName: String,
    v: org.jetbrains.org.objectweb.asm.ClassVisitor,
  ) {
    val bytes = requireNotNull(r.bytesOf(internalName)) { "$internalName was not emitted" }
    org.jetbrains.org.objectweb.asm.ClassReader(bytes).accept(v, 0)
  }

  /** `owner.name+desc` of every method [internalName] invokes, filtered by [keep]. */
  private fun invocationsIn(
    r: InProcessKotlinCompiler.Result,
    internalName: String,
    keep: (String) -> Boolean,
  ): List<String> {
    val out = mutableListOf<String>()
    visit(
      r,
      internalName,
      object : org.jetbrains.org.objectweb.asm.ClassVisitor(org.jetbrains.org.objectweb.asm.Opcodes.ASM9) {
        override fun visitMethod(a: Int, n: String?, d: String?, s: String?, e: Array<out String>?) =
          object : org.jetbrains.org.objectweb.asm.MethodVisitor(
            org.jetbrains.org.objectweb.asm.Opcodes.ASM9,
          ) {
            override fun visitMethodInsn(op: Int, owner: String, mn: String, md: String, itf: Boolean) {
              if (keep(mn)) out += "$owner.$mn$md"
            }
          }
      },
    )
    return out.distinct().sorted()
  }

  /** Every `super#...` string constant [internalName] carries. */
  private fun superKeysIn(r: InProcessKotlinCompiler.Result, internalName: String): List<String> {
    val out = mutableListOf<String>()
    visit(
      r,
      internalName,
      object : org.jetbrains.org.objectweb.asm.ClassVisitor(org.jetbrains.org.objectweb.asm.Opcodes.ASM9) {
        override fun visitMethod(a: Int, n: String?, d: String?, s: String?, e: Array<out String>?) =
          object : org.jetbrains.org.objectweb.asm.MethodVisitor(
            org.jetbrains.org.objectweb.asm.Opcodes.ASM9,
          ) {
            override fun visitLdcInsn(value: Any?) {
              if (value is String && value.startsWith(SUPER_KEY_PREFIX)) out += value
            }
          }
      },
    )
    return out.distinct().sorted()
  }

  private fun declaredMethodsOf(r: InProcessKotlinCompiler.Result, internalName: String): List<String> {
    val out = mutableListOf<String>()
    visit(
      r,
      internalName,
      object : org.jetbrains.org.objectweb.asm.ClassVisitor(org.jetbrains.org.objectweb.asm.Opcodes.ASM9) {
        override fun visitMethod(a: Int, n: String?, d: String?, s: String?, e: Array<out String>?): org.jetbrains.org.objectweb.asm.MethodVisitor? {
          out += "$n$d"
          return null
        }
      },
    )
    return out.sorted()
  }

  /** Every emitted class, so a lifted anonymous object can be found without guessing its index. */
  private fun emitted(r: InProcessKotlinCompiler.Result, prefix: String): List<String> =
    r.emittedClassInternalNames().filter { it.startsWith(prefix) }

  // ── The shapes ────────────────────────────────────────────────────────────

  private val initBlockSuperCall = """
    package demo
    open class Base(val cfg: Int) { open fun setup() {} }
    class Sub(c: Int) : Base(c) { init { super.setup() } }
  """

  private val fieldInitSuperCall = """
    package demo
    open class Base(val cfg: Int) { open fun compute(): Int = 7 }
    class Sub(c: Int) : Base(c) { val derived: Int = super.compute() + 1 }
  """

  @Test fun `an init-block super call reaches the sibling as a super dispatch, not a synthetic accessor`() {
    val r = compile("init-block", initBlockSuperCall)

    assertEquals(
      "the init{} super call must be folded into a super# dispatch",
      listOf("super#demo/Base#setup()V"),
      superKeysIn(r, "demo/Sub_INTERP"),
    )
    assertEquals(
      "the sibling must not lean on a kotlinc-synthesised accessor",
      emptyList<String>(),
      invocationsIn(r, "demo/Sub_INTERP") { it.startsWith("access$") },
    )
    // ...and the user class is not forced to grow one, so the APK is unchanged in the only way that matters here.
    assertTrue(
      "the user class must carry no super accessor: ${declaredMethodsOf(r, "demo/Sub")}",
      declaredMethodsOf(r, "demo/Sub").none { it.startsWith("access\$setup") },
    )
  }

  @Test fun `a non-ctor-param field initialiser super call is folded the same way`() {
    val r = compile("field-init", fieldInitSuperCall)

    assertEquals(
      listOf("super#demo/Base#compute()I"),
      superKeysIn(r, "demo/Sub_INTERP"),
    )
    assertEquals(
      emptyList<String>(),
      invocationsIn(r, "demo/Sub_INTERP") { it.startsWith("access$") },
    )
  }

  /**
   * The reload contract.
   *
   * Frozen as a relation between two builds rather than as a constant: compile the source without the super
   * calls, compile it with them, and require that every method the second build's `hotswanInit` calls on the user
   * class is resolvable against the first build's real `.class`, because at reload time that first build is what
   * is installed on the device and a push cannot add members to it. Without the super dispatch this fails on
   * `access$setup$s2063089` and `access$compute$s2063089`.
   */
  @Test fun `the accessors a reload needs must already exist in the installed class`() {
    val installed = compile(
      "reload-before",
      """
        package demo
        open class Base(val cfg: Int) { open fun setup() {}; open fun compute(): Int = 3 }
        class Sub(c: Int) : Base(c) {
          init { }
          val derived: Int = 1
        }
      """,
    )
    val edited = compile(
      "reload-after",
      """
        package demo
        open class Base(val cfg: Int) { open fun setup() {}; open fun compute(): Int = 3 }
        class Sub(c: Int) : Base(c) {
          init { super.setup() }
          val derived: Int = super.compute()
        }
      """,
    )

    val installedMembers = declaredMethodsOf(installed, "demo/Sub").map { it.substringBefore('(') }
    val needed = invocationsIn(edited, "demo/Sub_INTERP") { true }
      .filter { it.startsWith("demo/Sub.") }
      .map { it.removePrefix("demo/Sub.").substringBefore('(') }

    val missing = needed.filterNot { it in installedMembers }
    assertEquals(
      "the edited sibling calls user-class members the installed build does not have: " +
        "$missing (installed=$installedMembers)",
      emptyList<String>(),
      missing,
    )
    // Non-vacuity guard for this test: the edited build must really contain the super calls, or "nothing missing"
    // would be trivially true.
    assertEquals(
      listOf("super#demo/Base#compute()I", "super#demo/Base#setup()V"),
      superKeysIn(edited, "demo/Sub_INTERP"),
    )
  }

  /**
   * Depth: a two-level chain is the one shape where "which class holds the `super`" cannot be got wrong. At three
   * levels the intervening class overrides, so the key must name the direct super (`Mid`), not the root.
   */
  @Test fun `a three-level user chain keys the super dispatch at the direct supertype`() {
    val r = compile(
      "three-level",
      """
        package demo
        open class Root(val cfg: Int) { open fun setup(): Int = 1 }
        open class Mid(c: Int) : Root(c) { override fun setup(): Int = 2 }
        class Leaf(c: Int) : Mid(c) {
          var seen: Int = 0
          init { seen = super.setup() }
        }
      """,
    )
    assertEquals(
      listOf("super#demo/Mid#setup()I"),
      superKeysIn(r, "demo/Leaf_INTERP"),
    )
    // Only the super accessor must be gone. `access$setSeen$p` is the unrelated private-field accessor the sibling's
    // cross-class write needs (see `ClassSplitter.shouldRewrite`'s KDoc); it exists in every build of this source,
    // edited or not, so it is not the reload hazard.
    assertEquals(
      emptyList<String>(),
      invocationsIn(r, "demo/Leaf_INTERP") { it.startsWith("access\$setup") },
    )
  }

  /**
   * The premise under `CtorHelperTransformer.visitCall`'s `nestedClassDepth` guard.
   *
   * A `super.` call inside a local class / anonymous object declared in the copied ctor body belongs to that class,
   * which keeps a real supertype in the emitted bytecode and can express the `invokespecial` natively, so the fold
   * is suppressed there, matching `visitInstanceInitializerCall` and `visitDelegatingConstructorCall`.
   *
   * That guard's population is currently empty, and this test is why: a class that declares a class inside its
   * constructor body is refused a sibling outright (three independent shapes, none of which emits `Sub_INTERP`),
   * so the nested IR is discarded before it can ship either way. Deleting the guard therefore flips nothing; it is
   * kept as a correctness invariant for when this refusal narrows, and this test is the tripwire.
   *
   * If one of these three starts emitting a sibling, re-check the guard rather than deleting this assertion.
   */
  @Test fun `a class declaring a class in its ctor body gets no sibling, which empties the nested-fold guard`() {
    val shapes = mapOf(
      "anonymous object in init{}" to (
        "demo/Sub_INTERP" to """
          package demo
          open class Cb { open fun ping(): Int = 1 }
          open class Base(val cfg: Int)
          class Sub(c: Int) : Base(c) {
            var v: Int = 0
            init {
              val cb = object : Cb() { override fun ping(): Int = super.ping() + 1 }
              v = cb.ping()
            }
          }
        """
        ),
      "local class in init{}" to (
        "demo/Sub_INTERP" to """
          package demo
          open class Cb { open fun ping(): Int = 1 }
          open class Base(val cfg: Int)
          class Sub(c: Int) : Base(c) {
            var v: Int = 0
            init {
              class Local : Cb() { override fun ping(): Int = super.ping() + 1 }
              v = Local().ping()
            }
          }
        """
        ),
      "local class in a field initialiser" to (
        "demo/Sub_INTERP" to """
          package demo
          open class Cb { open fun ping(): Int = 1 }
          open class Base(val cfg: Int)
          class Sub(c: Int) : Base(c) {
            val v: Int = run { class L : Cb() { override fun ping(): Int = super.ping() + 2 }; L().ping() }
          }
        """
        ),
    )
    for ((label, spec) in shapes) {
      val (sibling, source) = spec
      val sink = mutableListOf<SkipRecord>()
      val r = InProcessKotlinCompiler.compile(
        workDir = tmp.newFolder("nested-" + label.filter { it.isLetter() }),
        sources = mapOf("Interpreter.kt" to interpreterStub, "Demo.kt" to source.trimIndent()),
        skipSink = sink,
      )
      assertTrue("compile of $label must succeed: ${r.messages}", r.success)
      assertTrue(
        "$label: a sibling appeared, so the nested-fold guard is now reachable — " +
          "re-check CtorHelperTransformer.visitCall. Emitted: ${r.emittedClassInternalNames()}",
        r.bytesOf(sibling) == null,
      )
      // Name the gate, so a future narrowing has to come through this test.
      //
      // These shapes each construct an object (`Local()`, `L()`, an anonymous object) inside a copied `init{}` on a
      // user super chain, which is the uninitialized-stores hazard. The primary gate recognises them and reports
      // `HELPER_SUPER_CTOR_NEW_ARG`, the more specific reason; the carrier backstop
      // (`HELPER_SUPER_CTOR_ON_CARRIER`) stays for the shapes that reach it with no `new`. The class is refused
      // either way and the refusal count is exactly one.
      assertEquals(
        "$label: expected exactly the carrier-super-ctor refusal: $sink",
        listOf(SkipReasonCode.HELPER_SUPER_CTOR_NEW_ARG),
        sink.map { it.reasonCode },
      )
      // The base classes still sibling normally, so this is a per-class refusal and
      // not a whole-file compile difference.
      assertTrue("$label: demo/Cb_INTERP should still be emitted", r.bytesOf("demo/Cb_INTERP") != null)
    }
  }

  /**
   * The `+ only` guard.
   *
   * Folding is not free: leaving a super-qualified call alone is itself a working strategy, because kotlinc rescues
   * it with an `access$<jvmName>$s<hash>` on the user class, and kotlinc's spelling of `<jvmName>` is
   * mangling-correct where ours is not. For a callee whose real JVM name carries an `internal` `$module` suffix or a
   * value-class `-<hash>` suffix, folding would replace a call that works with a `super#` key that resolves on
   * neither leg:
   *
   * ```
   * internal open val secret  -> key super#m1/Base#getSecret()...    real getSecret$test()
   * open val wrapped: W       -> key super#m2/Base#getWrapped()Lm2/W;  real getWrapped-yVPdiNs()Ljava/lang/String;
   * open fun make(): W        -> key super#m3/Base#make()Lm3/W;    real make-I4z7-u8()Ljava/lang/String;
   * ```
   *
   * So the fold declines there ([JvmDescriptors.superDispatchKeyResolves]) and the accessor comes back. This test
   * asserts the accessor by its real mangled name, so it is a relation to kotlinc's own output rather than a frozen
   * string of ours.
   */
  @Test fun `a callee whose real JVM name is mangled is not folded, and keeps kotlinc's rescue`() {
    val shapes = listOf(
      Triple(
        "internal property accessor",
        "getSecret\$test",
        """
          package demo
          open class Base(val cfg: Int) { internal open val secret: String get() = "s" }
          class Sub(c: Int) : Base(c) { var v: String = ""; init { v = super.secret } }
        """,
      ),
      Triple(
        "value-class-typed property",
        "getWrapped-",
        """
          package demo
          @JvmInline value class W(val raw: String)
          open class Base(val cfg: Int) { open val wrapped: W get() = W("w") }
          class Sub(c: Int) : Base(c) { var v: W = W(""); init { v = super.wrapped } }
        """,
      ),
      Triple(
        "value-class-returning function",
        "make-",
        """
          package demo
          @JvmInline value class W(val raw: String)
          open class Base(val cfg: Int) { open fun make(): W = W("m") }
          class Sub(c: Int) : Base(c) { var v: W = W(""); init { v = super.make() } }
        """,
      ),
    )
    for ((label, mangledFragment, source) in shapes) {
      val r = compile("mangled-" + label.filter { it.isLetter() }, source)
      assertEquals(
        "$label: must NOT be folded — the key would resolve on neither leg",
        emptyList<String>(),
        superKeysIn(r, "demo/Sub_INTERP"),
      )
      val rescues = invocationsIn(r, "demo/Sub_INTERP") { it.contains(mangledFragment) }
      assertTrue(
        "$label: kotlinc's mangling-correct accessor must still be what the helper calls " +
          "(looked for '$mangledFragment' in ${invocationsIn(r, "demo/Sub_INTERP") { true }})",
        rescues.isNotEmpty(),
      )
    }
  }

  /**
   * The other direction of the same guard: three shapes whose key does resolve must still be folded, so the decline
   * cannot quietly grow into "never fold anything".
   *  - `internal fun`: the sibling copy is re-emitted `PUBLIC`, keeping the plain IR name, so the interpreted leg
   *    hits even though ART's is `setup$test()`;
   *  - `@JvmName` on an ordinary fun: same reason (`named` on the sibling, `realName` on ART);
   *  - `super<Iface>.f()` with a default body: the interface really declares `ping()I`.
   */
  @Test fun `a callee whose name is faithful on either leg is still folded`() {
    val shapes = listOf(
      "super#demo/Base#setup()I" to """
        package demo
        open class Base(val cfg: Int) { internal open fun setup(): Int = 1 }
        class Sub(c: Int) : Base(c) { var v: Int = 0; init { v = super.setup() } }
      """,
      "super#demo/Base#named()I" to """
        package demo
        open class Base(val cfg: Int) { @JvmName("realName") fun named(): Int = 5 }
        class Sub(c: Int) : Base(c) { var v: Int = 0; init { v = super.named() } }
      """,
      "super#demo/Ifc#ping()I" to """
        package demo
        interface Ifc { fun ping(): Int = 3 }
        open class Base(val cfg: Int)
        class Sub(c: Int) : Base(c), Ifc { var v: Int = 0; init { v = super<Ifc>.ping() } }
      """,
    )
    for ((expectedKey, source) in shapes) {
      val r = compile("faithful-" + expectedKey.filter { it.isLetterOrDigit() }, source)
      assertEquals(
        listOf(expectedKey),
        superKeysIn(r, "demo/Sub_INTERP"),
      )
    }
  }

  /** A ctor helper with no super method call must gain no dispatch at all. */
  @Test fun `a ctor helper with no super call carries no super dispatch`() {
    val r = compile(
      "no-super-call",
      """
        package demo
        open class Base(val cfg: Int) { open fun setup() {} }
        class Sub(c: Int) : Base(c) {
          var v: Int = 0
          init { v = cfg + 1 }
        }
      """,
    )
    assertEquals(emptyList<String>(), superKeysIn(r, "demo/Sub_INTERP"))
  }

  private companion object {
    /**
     * Mirrors `InterpreterDispatcher.SUPER_KEY_PREFIX`. `:interpreter-compiler` does not depend on
     * `:interpreter-runtime-core`, so the two ends of this wire contract are pinned separately; this literal is
     * the compiler end of it.
     */
    const val SUPER_KEY_PREFIX = "super#"
  }
}
