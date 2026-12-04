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
 * A `super.<property>` dispatch key must name a method the real superclass declares.
 *
 * A `super#` key is resolved at runtime against the real, kotlinc-compiled superclass:
 * `StackInterpreter.dispatchSuperCall` walks the interpreted super chain and then hands the
 * same `nameAndDesc` to `ReflectionArtBridge`'s `findSpecial`, which matches by JVM name. An
 * IR-named key such as `super#…#<get-label>()Ljava/lang/String;` for a member compiled as
 * `getLabel()` misses on every leg and ends in `NoSuchMethodError` or a silent type-default.
 * `<get-…>` is not even a legal JVM method name.
 *
 * The mapping is deliberately narrow:
 *
 *  - it applies only when the callee is a property accessor
 *    (`correspondingPropertySymbol != null`);
 *  - it does not touch an ordinary function, because there the sibling carries the method
 *    under its IR name, and renaming would make the interpreted walk miss a sibling method it
 *    finds and silently fall back to the stale native body.
 *
 * Custom-bodied accessors are copied to the sibling (`ClassSplitter.splittableFunctionsOf`)
 * under the same JVM name, so one function ([JvmDescriptors.jvmNameAndDescOf]) serves the
 * ordinary key and the `super#` key alike, and the `super#` key resolves on the interpreted leg
 * as well as ART's.
 *
 * Both halves are pinned here, so a future widening has to break a test on purpose.
 */
class SuperDispatchKeyNameTest {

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
      sources = mapOf("Interpreter.kt" to interpreterStub, "Prop.kt" to source.trimIndent()),
    )
    // Assert on the messages as well as the exit code, so a fixture typo surfaces as its frontend
    // error rather than as a missing class.
    assertTrue("compile of $dir must succeed: ${r.messages}", r.success)
    assertEquals(
      "compile of $dir must report no ERROR",
      emptyList<String>(),
      r.messages.filter { it.startsWith("ERROR") },
    )
    return r
  }

  private fun superKeysIn(r: InProcessKotlinCompiler.Result, internalName: String): List<String> {
    val bytes = requireNotNull(r.bytesOf(internalName)) { "$internalName was not emitted" }
    val out = mutableListOf<String>()
    org.jetbrains.org.objectweb.asm.ClassReader(bytes).accept(
      object : org.jetbrains.org.objectweb.asm.ClassVisitor(org.jetbrains.org.objectweb.asm.Opcodes.ASM9) {
        override fun visitMethod(a: Int, n: String?, d: String?, s: String?, e: Array<out String>?) =
          object : org.jetbrains.org.objectweb.asm.MethodVisitor(
            org.jetbrains.org.objectweb.asm.Opcodes.ASM9,
          ) {
            override fun visitLdcInsn(value: Any?) {
              if (value is String && value.startsWith("super#")) out += value
            }
          }
      },
      0,
    )
    return out.distinct().sorted()
  }

  /** Load [fqcn] out of [r]'s real output, so assertions are against kotlinc's own naming. */
  private fun loadReal(r: InProcessKotlinCompiler.Result, fqcn: String): Class<*> =
    Class.forName(
      fqcn,
      true,
      java.net.URLClassLoader(
        arrayOf(r.classesDir.toURI().toURL()),
        ClassLoader.getSystemClassLoader(),
      ),
    )

  private val propertyShapes = """
    package prop
    open class UBase {
      open val label: String get() = "base"
      open val isVisible: Boolean get() = true
      open var count: Int = 0
      @get:JvmName("customName") val renamed: String get() = "r"
    }
    class USub : UBase() {
      fun readLabel(): String = super.label
      fun readVisible(): Boolean = super.isVisible
      fun readCount(): Int = super.count
      fun bump() { super.count = 5 }
      fun readRenamed(): String = super.renamed
    }
  """

  /**
   * The load-bearing assertion, and it is a **relation to kotlinc's own output**, not a
   * table of expected strings: every method a `super#` key names must actually be
   * declared on the real compiled owner class.
   */
  @Test fun `every emitted super key names a method the real superclass actually declares`() {
    val r = compile("resolvable", propertyShapes)
    val ubase = loadReal(r, "prop.UBase")
    val declared = ubase.declaredMethods.map { it.name }.toSet()

    val keys = superKeysIn(r, "prop/USub_INTERP")
    assertEquals("all five super-property accesses must emit a key", 5, keys.size)

    val unresolvable = keys.filterNot { key ->
      key.substringAfterLast('#').substringBefore('(') in declared
    }
    assertEquals(
      "these keys name no member of the real prop.UBase (declares $declared)",
      emptyList<String>(),
      unresolvable,
    )
  }

  /**
   * The `is`-prefix rule specifically, because "prepend get and capitalise" is the
   * obvious wrong answer: `val isVisible` is `isVisible()`, never `getIsVisible()`.
   * Taken from the compiler's own `JvmAbi`, so it cannot drift from kotlinc.
   */
  @Test fun `getter setter and the is-prefix rule all match kotlinc`() {
    val r = compile("names", propertyShapes)
    assertEquals(
      listOf(
        "super#prop/UBase#customName()Ljava/lang/String;",
        "super#prop/UBase#getCount()I",
        "super#prop/UBase#getLabel()Ljava/lang/String;",
        "super#prop/UBase#isVisible()Z",
        "super#prop/UBase#setCount(I)V",
      ),
      superKeysIn(r, "prop/USub_INTERP"),
    )
  }

  /**
   * **The other direction, and the reason the mapping is accessor-only.** An ordinary
   * function's copy on the `_INTERP` sibling is emitted under its IR name, so the key
   * must stay the IR name, even for the two shapes whose real JVM name is mangled
   * (`internal` ⇒ `f$module`, a value-class parameter ⇒ `f-<hash>`).
   *
   * These two keys are consequently still unresolvable against the real superclass. That is
   * a known method-and-property-wide gap, not fixed here, because a one-sided rename would
   * trade an ART-leg miss for an interpreted-leg miss. This test freezes the current,
   * deliberate answer so that widening it is a decision, not an accident.
   */
  @Test fun `an ordinary function keeps its IR name, including the mangled shapes we do not handle`() {
    val r = compile(
      "ordinary",
      """
        package ord
        @JvmInline
        value class Wrapped(val raw: String)
        open class UBase {
          open fun plainFn(): String = "p"
          internal fun internalFn(): String = "i"
          open fun takesValue(w: Wrapped): String = w.raw
          @JvmName("renamedFn") fun jvmNamedFn(): String = "j"
        }
        class USub : UBase() {
          fun a(): String = super.plainFn()
          fun b(): String = super.internalFn()
          fun c(): String = super.takesValue(Wrapped("z"))
          fun d(): String = super.jvmNamedFn()
        }
      """,
    )
    assertEquals(
      listOf(
        "super#ord/UBase#internalFn()Ljava/lang/String;",
        "super#ord/UBase#jvmNamedFn()Ljava/lang/String;",
        "super#ord/UBase#plainFn()Ljava/lang/String;",
        "super#ord/UBase#takesValue(Lord/Wrapped;)Ljava/lang/String;",
      ),
      superKeysIn(r, "ord/USub_INTERP"),
    )

    // `jvmNamedFn` is the case that proves the accessor-only scoping rather than merely
    // freezing it: the real class calls it `renamedFn`, but the `_INTERP` sibling copies
    // it as `jvmNamedFn` (annotations are not carried onto the copy), and the interpreted
    // leg is checked first. Emitting `renamedFn` would miss the sibling and silently run
    // the stale native body.
    val declared = loadReal(r, "ord.UBase").declaredMethods.map { it.name }.toSet()
    assertTrue("the real class really did rename it", "renamedFn" in declared && "jvmNamedFn" !in declared)
    assertTrue(
      "…and the sibling really did NOT: ${siblingMethodNames(r, "ord/UBase_INTERP")}",
      "jvmNamedFn" in siblingMethodNames(r, "ord/UBase_INTERP"),
    )

    // And the other half: two of these do not resolve against the real class, by design.
    assertTrue("plainFn is the one that resolves today", "plainFn" in declared)
    assertTrue("internal mangling is UNHANDLED — see the kdoc", "internalFn" !in declared)
    assertTrue("value-class mangling is UNHANDLED — see the kdoc", "takesValue" !in declared)
  }

  private fun siblingMethodNames(r: InProcessKotlinCompiler.Result, internalName: String): Set<String> {
    val bytes = requireNotNull(r.bytesOf(internalName)) { "$internalName was not emitted" }
    val out = mutableSetOf<String>()
    org.jetbrains.org.objectweb.asm.ClassReader(bytes).accept(
      object : org.jetbrains.org.objectweb.asm.ClassVisitor(org.jetbrains.org.objectweb.asm.Opcodes.ASM9) {
        override fun visitMethod(a: Int, n: String?, d: String?, s: String?, e: Array<out String>?): org.jetbrains.org.objectweb.asm.MethodVisitor? {
          out += n.orEmpty()
          return null
        }
      },
      0,
    )
    return out
  }

  /**
   * **The premise the accessor-only rename rests on**, asserted as relations:
   *
   *  - **no sibling may carry the IR spelling.** `<get-label>` is not a legal JVM method
   *    name; a sibling carrying one would fail `ClassCodegen.hasInvalidName()`, and no key
   *    could name it (`InterpretedClass.findValueClassToleratedMethod` refuses any query
   *    starting `<`). This invariant must never relax.
   *  - **every accessor a sibling carries must be spelled exactly as the `super#` key spells
   *    it**, i.e. `JvmDescriptors.jvmNameOf`. This is what makes one name space out of two,
   *    and it is asserted against the key strings this same fixture emits, not against a
   *    hand-written table.
   *  - **a `DEFAULT_PROPERTY_ACCESSOR` is not siblinged.** `var count: Int = 0` in
   *    [propertyShapes] has a synthesised getter/setter with a backing field; admitting
   *    those would put an interpreter hop on every trivial property read in an app. See
   *    `ClassSplitter.splittableFunctionsOf`.
   *
   * Scope: this asserts over compiler output. The artifact the runtime loads is the
   * post-`ClassFileAsmUtils` merged `.bytes`, which also carries JVM-named accessors; a
   * merged-bytes guard would have to live in `:interpreter-compiler-gradle`.
   */
  @Test fun `a sibling carries accessors ONLY under the JVM name, and never a default one`() {
    val r = compile("premise", propertyShapes)
    val keyNames = superKeysIn(r, "prop/USub_INTERP")
      .map { it.substringAfterLast('#').substringBefore('(') }
      .toSet()
    assertEquals(
      "the fixture must still emit all five super-property keys",
      setOf("getLabel", "isVisible", "getCount", "setCount", "customName"),
      keyNames,
    )

    var sawAnyAccessor = false
    for (name in r.emittedClassInternalNames().filter { it.endsWith("_INTERP") }) {
      val methods = siblingMethodNames(r, name)
      assertTrue(
        "$name carries an IR-spelled accessor, which is not a legal JVM method name: $methods",
        methods.none { it.startsWith("<get-") || it.startsWith("<set-") },
      )
      val accessors = methods.intersect(keyNames)
      sawAnyAccessor = sawAnyAccessor || accessors.isNotEmpty()
      // `var count: Int = 0` is a DEFAULT_PROPERTY_ACCESSOR: the narrowing keeps it native.
      assertEquals(
        "a default backing-field accessor must stay native: $name carries $methods",
        emptySet<String>(),
        methods.intersect(setOf("getCount", "setCount")),
      )
    }
    assertTrue(
      "the family-A change must actually have siblinged the custom accessors — " +
        "if this fails the whole cycle is vacuous",
      sawAnyAccessor,
    )
  }
}
