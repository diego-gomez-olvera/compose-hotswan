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
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.jetbrains.org.objectweb.asm.tree.FieldInsnNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * **A baseline must never name a field that no class declares.**
 *
 * ## The hazard
 *
 * ```kotlin
 * @Stable class CommonTextInputState {
 *   private val _input = mutableStateOf("")
 *   val input by _input
 * }
 * ```
 *
 * The JVM backend does not emit an `input$delegate` field for that property (see
 * [JvmDelegateElision]), but at IR-extension time the property still carries one, so an unguarded
 * `copyConstructorsAsStaticHelpers` would generate `self.input$delegate = <this>.<get-_input>()`
 * into `hotswanInit`. (An unguarded `copyUserFieldsToSibling` would declare a phantom field of its
 * own on the sibling for a delegate that does not read `this`, which is what `ObjectDelegated`
 * below pins.) The sibling ships as the runtime baseline (`assets/hotswan-v2/classes/<fqcn>.bytes`,
 * renamed back onto the user class), the interpreter performs that store reflectively against the
 * real ART instance, and `NoSuchFieldError` is thrown inside the first composition. The runtime
 * swallows it to keep the app alive, so the user sees a `Scaffold` whose body slot composed nothing
 * and then `NoSuchElementException: List is empty` out of `ScaffoldLayout`, with no edit made.
 *
 * ## What this pins
 *
 * The general invariant, not the one shape: **every field a generated class references must exist
 * on the class that will hold it at run time.** For a `_INTERP` sibling that class is the user
 * class it is renamed onto, which is why a field the sibling declares and the user class does not
 * is still a violation. Three delegate shapes in the corpus below are elided by the backend
 * (`by <final property>`, `by <object>`, `by this::y`) and two are not (`by lazy`, and an ordinary
 * constructor-parameter field). The latter two are the controls that keep the guard from being
 * "stop emitting delegate stores".
 *
 * ## Non-vacuity
 *
 * Drop the [JvmDelegateElision] guard in `copyConstructorsAsStaticHelpers` and
 * [`a generated class never references a field that will not exist`] fails on three classes plus
 * [`the elided delegate store is gone`]; drop it in `copyUserFieldsToSibling` and the
 * `ObjectDelegated` sibling fails the same test; drop only the pre-upgrade property-reference arm
 * and `RefDelegated` fails. The [`a delegate field the backend does emit is still initialised`]
 * and [`a constructor-parameter field the sibling does not declare is still written`] controls
 * fail if the guard is widened to all delegated properties or to all non-declared fields.
 */
class BaselineFieldReferenceInvariantTest {

  @get:Rule val tmp = TemporaryFolder()

  private val interpreterStub = """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? = null
    }
  """.trimIndent()

  /**
   * `Box` + `boxOf` stand in for `MutableState` + `mutableStateOf`: what the backend's optimizer
   * keys on is a delegate read through a final property of the same instance, which is the shape
   * `private val _input = mutableStateOf("")` has and which Compose is not needed to reproduce.
   */
  private val corpus = """
    package demo

    import kotlin.reflect.KProperty

    class Box<T>(var value: T)
    operator fun <T> Box<T>.getValue(thisObj: Any?, property: KProperty<*>): T = value
    operator fun <T> Box<T>.setValue(thisObj: Any?, property: KProperty<*>, v: T) { value = v }
    fun <T> boxOf(v: T): Box<T> = Box(v)

    // The reported delegate-field shape, verbatim.
    class CommonTextInputState {
      private val _input = boxOf("")
      val input by _input
    }

    object Fixed {
      operator fun getValue(thisObj: Any?, property: KProperty<*>): String = "fixed"
    }

    // `IrGetSingletonValue` delegate: elided too, so the sibling must not DECLARE the phantom.
    class ObjectDelegated {
      val tag by Fixed
    }

    // Property-reference delegate: elided by `PropertyReferenceDelegationLowering`.
    class RefDelegated {
      var y: Int = 1
      val r by this::y
    }

    // CONTROL: a real delegate field. Must keep its declaration and every store.
    class LazyDelegated {
      val heavy by lazy { "computed" }
    }

    // CONTROL: ctor-param backed fields, which the sibling deliberately does NOT declare.
    class CtorBacked(val a: Int, val b: String)
  """.trimIndent()

  private fun compile(): InProcessKotlinCompiler.Result {
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder("corpus"),
      sources = mapOf("Interpreter.kt" to interpreterStub, "Demo.kt" to corpus),
    )
    assertTrue("the corpus must compile: ${r.messages}", r.success)
    assertEquals(
      "the corpus must report no ERROR",
      emptyList<String>(),
      r.messages.filter { it.startsWith("ERROR") },
    )
    return r
  }

  private fun nodesOf(r: InProcessKotlinCompiler.Result): Map<String, ClassNode> =
    r.emittedClassInternalNames().associateWith { name ->
      ClassNode().also { ClassReader(r.bytesOf(name)!!).accept(it, 0) }
    }

  /** `name:descriptor` of every field [node] declares. */
  private fun declared(node: ClassNode): Set<String> =
    node.fields.mapTo(HashSet()) { "${it.name}:${it.desc}" }

  /**
   * Declared fields of [owner] plus those of every superclass that is also in the output. A chain
   * that leaves the output (`kotlin/jvm/internal/PropertyReference0Impl.receiver`) cannot be
   * answered from these bytes, so such a reference is declined rather than judged; the count is
   * reported so "0 violations" can never mean "nothing was examined".
   */
  private fun declaredIncludingSupers(owner: String, all: Map<String, ClassNode>): Set<String>? {
    val out = HashSet<String>()
    var cursor: String? = owner
    while (cursor != null) {
      val node = all[cursor] ?: return null
      out += declared(node)
      cursor = node.superName?.takeIf { it != "java/lang/Object" }
    }
    return out
  }

  /**
   * The class a reference to [owner] actually resolves against at run time. A `_INTERP` sibling is
   * renamed back onto its user class by `BytecodeExtractorTask` before it ships as the baseline,
   * and the interpreter performs its field access against the real ART instance of that class.
   */
  private fun runtimeOwner(owner: String, all: Map<String, ClassNode>): String {
    val user = owner.removeSuffix("_INTERP")
    return if (owner.endsWith("_INTERP") && all.containsKey(user)) user else owner
  }

  @Test
  fun `a generated class never references a field that will not exist`() {
    val all = nodesOf(compile())
    val violations = ArrayList<String>()
    var examined = 0
    var declined = 0
    for ((name, node) in all) {
      for (method in node.methods) {
        for (insn in method.instructions.toArray().filterIsInstance<FieldInsnNode>()) {
          val owner = runtimeOwner(insn.owner, all)
          val fields = declaredIncludingSupers(owner, all)
          if (fields == null) {
            declined += 1
            continue
          }
          examined += 1
          if ("${insn.name}:${insn.desc}" !in fields) {
            violations += "$name.${method.name}${method.desc} -> $owner.${insn.name}:${insn.desc}"
          }
        }
      }
    }
    // The denominator first: a green verdict here is only worth the number of references behind it.
    assertTrue(
      "the check examined $examined references (declined $declined) - it must not be vacuous",
      examined >= 20,
    )
    assertEquals(
      "a field reference that resolves against a class NOT declaring it is a NoSuchFieldError the " +
        "moment the interpreter runs that instruction (examined $examined, declined $declined)",
      emptyList<String>(),
      violations,
    )
  }

  @Test
  fun `the elided delegate store is gone`() {
    val all = nodesOf(compile())
    val sibling = all.getValue("demo/CommonTextInputState_INTERP")
    val helpers = sibling.methods.filter { it.name == "hotswanInit" }
    assertTrue("the ctor helpers must still be emitted, or this test proves nothing", helpers.size == 2)
    for (helper in helpers) {
      // Set equality, not "does not contain input\$delegate": a store that changes shape must be
      // looked at rather than slipping through a name-keyed assertion.
      assertEquals(
        "hotswanInit${helper.desc} must initialise the real field and nothing else",
        listOf("demo/CommonTextInputState._input:Ldemo/Box;"),
        helper.instructions.toArray().filterIsInstance<FieldInsnNode>()
          .map { "${it.owner}.${it.name}:${it.desc}" },
      )
    }
    assertEquals(
      "the user class itself must not declare a delegate field either, or the premise is wrong",
      setOf("\$\$delegatedProperties:[Lkotlin/reflect/KProperty;", "_input:Ldemo/Box;"),
      declared(all.getValue("demo/CommonTextInputState")),
    )
  }

  @Test
  fun `a delegate field the backend does emit is still initialised`() {
    val all = nodesOf(compile())
    val user = all.getValue("demo/LazyDelegated")
    val sibling = all.getValue("demo/LazyDelegated_INTERP")
    assertTrue(
      "kotlinc must still emit heavy\$delegate on the user class, or this control is inverted",
      "heavy\$delegate:Lkotlin/Lazy;" in declared(user),
    )
    assertTrue(
      "the sibling must still declare heavy\$delegate",
      "heavy\$delegate:Lkotlin/Lazy;" in declared(sibling),
    )
    val stores = sibling.methods.flatMap { m ->
      m.instructions.toArray().filterIsInstance<FieldInsnNode>().map { "${it.owner}.${it.name}" }
    }
    assertTrue(
      "every emitted body that builds a LazyDelegated must still store the delegate: $stores",
      stores.count { it.endsWith(".heavy\$delegate") } == 3,
    )
  }

  @Test
  fun `a constructor-parameter field the sibling does not declare is still written`() {
    val all = nodesOf(compile())
    val sibling = all.getValue("demo/CtorBacked_INTERP")
    assertEquals(
      "a ctor-param field is deliberately NOT declared on the sibling; it is written on the user " +
        "class, which is exactly why the invariant is 'the class it resolves against', not 'its own'",
      emptySet<String>(),
      declared(sibling),
    )
    val stores = sibling.methods.filter { it.name == "hotswanInit" }.map { m ->
      m.instructions.toArray().filterIsInstance<FieldInsnNode>()
        .map { "${it.owner}.${it.name}:${it.desc}" }
    }
    assertEquals(
      "both helper shapes must still write both ctor-param fields",
      List(2) { listOf("demo/CtorBacked.a:I", "demo/CtorBacked.b:Ljava/lang/String;") },
      stores,
    )
  }
}
