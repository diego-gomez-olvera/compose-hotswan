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
import org.jetbrains.org.objectweb.asm.Type
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.jetbrains.org.objectweb.asm.tree.InsnNode
import org.jetbrains.org.objectweb.asm.tree.IntInsnNode
import org.jetbrains.org.objectweb.asm.tree.LdcInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodNode
import org.jetbrains.org.objectweb.asm.tree.VarInsnNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.URLClassLoader

/**
 * The `$default` ctor-helper must honour `$mask`, so a defaulted parameter the caller supplied keeps the
 * caller's value.
 *
 * `copyConstructorsAsStaticHelpers` synthesises the `hotswanInit(self, p0..pN, int..., Marker)` helper that
 * stands in for kotlinc's masked `$default` constructor whenever the interpreter builds an instance. Ignoring
 * the mask (`field_i = (param_i has a default) ? <default_i> : p_i`) breaks any explicit-arg construction that
 * overrides some defaults. For example, a shape constructed as `RoundRectShape(seed, roughness, tremor,
 * cornerRadius = ..., borderThickness = ...)` supplies five of eight parameters and defaults three
 * (`$mask = 0b10011000 = 152`); with the mask ignored, `borderThickness` comes back as `0.dp` and the class's
 * own `require(borderThickness > 0)` throws on the first composition. The stack then points at
 * `ReflectionArtBridge.invokeConstructor`, which is only where interpreted code allocates `require`'s
 * exception, not where the defect is.
 *
 * ## Why the oracle is kotlinc, never the artifact under test
 *
 * Every expectation here is read off the `$default` constructor kotlinc emits into the same class file, or
 * computed from the class's declared descriptor, never off `hotswanInit`. A pin that derives its expectation
 * from the artifact it checks cannot fail. So:
 *
 *  - [`the helper is field-for-field identical to kotlinc's own $default bridge`] and friends execute both
 *    constructors with identical arguments and compare every field. kotlinc's lowering is the specification.
 *  - [`the mask bits the helper tests are exactly the bits kotlinc's bridge tests`] compares the
 *    `(mask local slot, bit constant)` pairs of the two methods. The slots are directly comparable because the
 *    helper's `self` and the constructor's `this` both occupy slot 0, so every parameter lands on the same local
 *    index in both.
 *
 * ## The Kotlin lowering this pins (javap, Kotlin 2.4.10)
 *
 *  - bit `i % 32` of mask word `i / 32` means argument `i` was omitted: set means use the default, clear means
 *    use the passed value. `i` indexes the source value parameters.
 *  - `ceil(n / 32)` mask words: 32 params give 1, 33 give 2, 64 give 2, 65 give 3. Bit 31 is `1 shl 31`.
 *  - the bridge resolves arguments into their own slots in declaration order before calling `<init>`, so a
 *    default that reads an earlier parameter sees that parameter's selected value, and a default expression runs
 *    only when its argument is absent.
 *
 * ## Non-vacuity
 *
 * Restore the unconditional default (`thenPart` only, no `irIfThenElse`) and the four differential tests plus
 * the two bytecode pins fail. Break the bit indexing (`index + 1`, or `1 shl index` without the `% 32` word
 * split) and the differential tests plus
 * [`the mask bits the helper tests are exactly the bits kotlinc's bridge tests`] fail.
 */
class CtorHelperDefaultMaskTest {

  @get:Rule val tmp = TemporaryFolder()

  private val interpreterStub = """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? = null
    }
  """.trimIndent()

  // ── The corpus ────────────────────────────────────────────────────────────────────────────────

  /**
   * `Sketch` has eight parameters, the first undefaulted, and the call site under test defaults exactly indices
   * 3, 4 and 7 (`$mask = 152`). `label` is a non-null reference parameter with a default, which also exercises
   * the `checkNotNullParameter` relaxation: kotlinc's bridge hands it a literal `null` when omitted.
   *
   * `Chained` pins evaluation order, `Wide` the 32-bit word boundary, `Effect` the rule that a default
   * expression must not run for a supplied argument, and `Badge` that the value-class MARKER_ONLY tail keeps its
   * pass-through shape.
   */
  private val corpus = """
    package demo

    class Sketch(
      val seed: Int,
      val roughness: Float = 0.55f,
      val tremor: Float = 0.66f,
      val sweepWavelength: Float = 24.0f,
      val tremorWavelength: Float = 12.0f,
      val cornerRadius: Float = 8.0f,
      val borderThickness: Float = 0.0f,
      val label: String = "DEFAULTED",
    )

    class Chained(val a: Int = 1, val b: Int = a * 10, val c: Int = b + a)

    object Counter {
      @JvmStatic var n: Int = 0
      @JvmStatic fun bump(): Int { n += 1; return 99 }
    }

    class Effect(val a: Int = Counter.bump(), val b: Int = 7)

    @JvmInline value class Tint(val raw: Long)
    class Badge(val label: String, val accent: Tint, val rank: Int = 3)
  """.trimIndent()

  /** 40 `Int` parameters, all defaulted: kotlinc emits two mask words for this. */
  private val wideCorpus: String = buildString {
    appendLine("package demo")
    appendLine("class Wide(")
    for (i in 0 until WIDE_N) appendLine("  val q$i: Int = ${1000 + i},")
    appendLine(")")
  }

  // ── Compile + load ────────────────────────────────────────────────────────────────────────────

  private class App(val result: InProcessKotlinCompiler.Result, val loader: URLClassLoader)

  private fun compile(dir: String, source: String): App {
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder(dir),
      sources = mapOf("Interpreter.kt" to interpreterStub, "Demo.kt" to source),
    )
    // `exitCode == 0` alone is not a gate: a fixture with frontend ERRORs and zero emitted classes
    // still exits 0, which would surface later as a confusing "method not found".
    assertTrue("compile of $dir must succeed: ${r.messages}", r.success)
    assertEquals(
      "compile of $dir must report no ERROR",
      emptyList<String>(),
      r.messages.filter { it.startsWith("ERROR") },
    )
    return App(r, URLClassLoader(arrayOf(runnableCopyOf(r).toURI().toURL()), javaClass.classLoader))
  }

  /**
   * The emitted classes, copied with every instance field widened to public non-final, and nothing else
   * touched (method bodies least of all).
   *
   * `hotswanInit` lives on the `_INTERP` sibling and writes the user class's backing fields, which Kotlin emits
   * `private final`. In production that is never a JVM access: the sibling is not loaded and run, it is
   * interpreted (`StackInterpreter` walks these bytes and performs the field store reflectively, where
   * `private final` is no obstacle). Executing the helper directly (the only way to compare it against kotlinc's
   * bridge) reintroduces an access check the real path does not have, and `IllegalAccessError: tried to access
   * private field` is that artefact, not a defect. Widening the fields removes the artefact and leaves the
   * bytecode under test untouched.
   */
  private fun runnableCopyOf(r: InProcessKotlinCompiler.Result): java.io.File {
    val out = java.io.File(r.classesDir.parentFile, "runnable")
    for (f in r.classesDir.walkTopDown().filter { it.isFile }) {
      val dst = java.io.File(out, f.relativeTo(r.classesDir).path)
      dst.parentFile.mkdirs()
      if (f.extension != "class") {
        f.copyTo(dst, overwrite = true)
        continue
      }
      val reader = ClassReader(f.readBytes())
      val writer = org.jetbrains.org.objectweb.asm.ClassWriter(0)
      reader.accept(
        object : org.jetbrains.org.objectweb.asm.ClassVisitor(Opcodes.ASM9, writer) {
          override fun visitField(
            access: Int,
            name: String?,
            descriptor: String?,
            signature: String?,
            value: Any?,
          ): org.jetbrains.org.objectweb.asm.FieldVisitor {
            val relaxed = if (access and Opcodes.ACC_STATIC != 0) {
              access
            } else {
              access and (Opcodes.ACC_PRIVATE or Opcodes.ACC_PROTECTED or Opcodes.ACC_FINAL).inv() or
                Opcodes.ACC_PUBLIC
            }
            return super.visitField(relaxed, name, descriptor, signature, value)
          }
        },
        0,
      )
      dst.writeBytes(writer.toByteArray())
    }
    return out
  }

  private fun methodNode(app: App, internalName: String, name: String, desc: String): MethodNode {
    val bytes = requireNotNull(app.result.bytesOf(internalName)) { "$internalName was not emitted" }
    val node = ClassNode().also { ClassReader(bytes).accept(it, 0) }
    return node.methods.firstOrNull { it.name == name && it.desc == desc }
      ?: throw AssertionError(
        "$internalName has no $name$desc — only ${node.methods.filter { it.name == name }.map { it.desc }}",
      )
  }

  /**
   * `true` for a ctor helper under either name. `InlineClassLowering` mangles the JVM name of any function with a
   * value-class parameter, so `Badge`'s helpers ship as `hotswanInit-IS5Kgas` and friends, and a lookup keyed on
   * the bare name silently finds none.
   */
  private fun isHelper(name: String) = name == "hotswanInit" || name.startsWith("hotswanInit-")

  /** Every ctor-helper descriptor the sibling carries, sorted. */
  private fun helperDescriptors(app: App, sibling: String): List<String> {
    val bytes = requireNotNull(app.result.bytesOf(sibling)) { "$sibling was not emitted" }
    val node = ClassNode().also { ClassReader(bytes).accept(it, 0) }
    return node.methods.filter { isHelper(it.name) }.map { it.desc }.sorted()
  }

  private fun helperNode(app: App, sibling: String, desc: String): MethodNode {
    val bytes = requireNotNull(app.result.bytesOf(sibling)) { "$sibling was not emitted" }
    val node = ClassNode().also { ClassReader(bytes).accept(it, 0) }
    return node.methods.firstOrNull { isHelper(it.name) && it.desc == desc }
      ?: throw AssertionError("$sibling has no ctor helper $desc — only ${helperDescriptors(app, sibling)}")
  }

  // ── The two shapes under comparison ───────────────────────────────────────────────────────────

  /**
   * kotlinc's masked `$default` constructor for [cls]: `<init>(p0..pN, int..., Marker)V`. This is the oracle:
   * every expectation in this file is its behaviour or its bytecode.
   */
  private fun kotlincDefaultCtor(cls: Class<*>, maskWords: Int): java.lang.reflect.Constructor<*> {
    val marker = cls.classLoader.loadClass("kotlin.jvm.internal.DefaultConstructorMarker")
    return cls.declaredConstructors.first { c ->
      val p = c.parameterTypes
      p.size >= maskWords + 1 &&
        p.last() == marker &&
        (1..maskWords).all { p[p.size - 1 - it] == Int::class.javaPrimitiveType }
    }.also { it.isAccessible = true }
  }

  /** The `hotswanInit` whose descriptor is the `$default` ctor's, prefixed with the `self` param. */
  private fun maskedHelper(app: App, cls: Class<*>, sibling: String, maskWords: Int): java.lang.reflect.Method {
    val ctor = kotlincDefaultCtor(cls, maskWords)
    val want = "(L${cls.name.replace('.', '/')};" +
      ctor.parameterTypes.joinToString("") { Type.getDescriptor(it) } + ")V"
    val siblingClass = app.loader.loadClass(sibling.replace('/', '.'))
    return siblingClass.declaredMethods.firstOrNull {
      isHelper(it.name) && Type.getMethodDescriptor(it) == want
    }?.also { it.isAccessible = true }
      ?: throw AssertionError(
        "no ctor helper matching the \$default ctor. want=$want, have=${helperDescriptors(app, sibling)}",
      )
  }

  /**
   * Build via kotlinc's `$default` ctor, and separately via `hotswanInit` onto a carrier prefilled with poison,
   * then return the two field maps. Poison (never a default and never a passed value) means a field the helper
   * fails to write is caught too, not just one written wrongly.
   */
  private fun differential(
    app: App,
    className: String,
    sibling: String,
    args: List<Any?>,
    masks: List<Int>,
    poison: List<Any?>,
  ): Pair<Map<String, Any?>, Map<String, Any?>> {
    val cls = app.loader.loadClass(className)
    val tail = masks + listOf<Any?>(null)

    val expected = kotlincDefaultCtor(cls, masks.size).newInstance(*(args + tail).toTypedArray())

    val plain = cls.declaredConstructors.first { it.parameterTypes.size == args.size }
      .also { it.isAccessible = true }
    val actual = plain.newInstance(*poison.toTypedArray())
    maskedHelper(app, cls, sibling, masks.size).invoke(null, *(listOf(actual) + args + tail).toTypedArray())

    return fieldsOf(expected) to fieldsOf(actual)
  }

  private fun fieldsOf(o: Any): Map<String, Any?> = o.javaClass.declaredFields
    .filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }
    .associate {
      it.isAccessible = true
      it.name to it.get(o)
    }

  // ── Differential: the helper must reproduce kotlinc's bridge exactly ──────────────────────────

  @Test
  fun `the helper is field-for-field identical to kotlinc's own default bridge, for every mask`() {
    val app = compile("sketch", corpus)
    // Values that collide with no default, so "used the default" and "used the argument" are always
    // distinguishable. All 256 masks are compared: kotlinc emits no test at all for an undefaulted parameter's
    // bit, so both sides must ignore bit 0 alike.
    val args = listOf<Any?>(900, 9.1f, 9.2f, 9.3f, 9.4f, 9.5f, 9.6f, "PASSED")
    val poison = listOf<Any?>(-777, -7.1f, -7.2f, -7.3f, -7.4f, -7.5f, -7.6f, "POISON")
    for (mask in 0..255) {
      val (expected, actual) = differential(app, "demo.Sketch", "demo/Sketch_INTERP", args, listOf(mask), poison)
      assertEquals("mask=0b${Integer.toBinaryString(mask).padStart(8, '0')}", expected, actual)
    }
  }

  @Test
  fun `the realistic call site keeps the borderThickness it was given`() {
    // The realistic call: args [900, 0.4, 0.15, 0.0, 0.0, 16.0, 2.0, null] with $mask = 152, i.e.
    // sweepWavelength/tremorWavelength/label defaulted and the other five supplied. Omitted slots carry the type
    // default kotlinc passes, including the literal `null` for the non-null `label`, which is what the parameter
    // relaxation exists for.
    val app = compile("realistic", corpus)
    val args = listOf<Any?>(900, 0.4f, 0.15f, 0.0f, 0.0f, 16.0f, 2.0f, null)
    val poison = listOf<Any?>(-777, -7.1f, -7.2f, -7.3f, -7.4f, -7.5f, -7.6f, "POISON")
    val (expected, actual) = differential(app, "demo.Sketch", "demo/Sketch_INTERP", args, listOf(152), poison)

    assertEquals(expected, actual)
    // Spelled out, because this row is the user-visible failure: `require(borderThickness > 0)`.
    assertEquals(2.0f, actual["borderThickness"])
    assertEquals(16.0f, actual["cornerRadius"])
    assertEquals(0.4f, actual["roughness"])
    // ...and the three that really were omitted still get their defaults.
    assertEquals(24.0f, actual["sweepWavelength"])
    assertEquals(12.0f, actual["tremorWavelength"])
    assertEquals("DEFAULTED", actual["label"])

    // Non-vacuity: the class's own default for `borderThickness` is `0.0f`, so the `2.0f` above can only have
    // come from the argument. Assert that with every bit set (nothing supplied) it really is `0.0f`. If the corpus
    // defaults ever drift to match the arguments, this fails.
    val (_, allDefaults) =
      differential(app, "demo.Sketch", "demo/Sketch_INTERP", args, listOf(0xFF), poison)
    assertEquals(0.0f, allDefaults["borderThickness"])
    assertEquals(8.0f, allDefaults["cornerRadius"])
    assertEquals(0.55f, allDefaults["roughness"])
  }

  @Test
  fun `a default that reads an earlier parameter sees that parameter's selected value`() {
    // `Chained(a = 1, b = a * 10, c = b + a)`. With a supplied as 5 and b defaulted, kotlinc's bridge computes
    // b = 50 (from the supplied a), not 10. Getting the selection right but the order wrong (emitting the temps
    // after the field sets, or reading the raw parameter instead of the earlier temp) shows up here and nowhere
    // else.
    val app = compile("chained", corpus)
    val args = listOf<Any?>(5, 6, 7)
    val poison = listOf<Any?>(-71, -72, -73)
    for (mask in 0..7) {
      val (expected, actual) = differential(app, "demo.Chained", "demo/Chained_INTERP", args, listOf(mask), poison)
      assertEquals("mask=0b${Integer.toBinaryString(mask).padStart(3, '0')}", expected, actual)
    }
    // The row that discriminates order from mere selection, named explicitly.
    val (_, chained) = differential(app, "demo.Chained", "demo/Chained_INTERP", args, listOf(0b110), poison)
    assertEquals(mapOf("a" to 5, "b" to 50, "c" to 55), chained)
  }

  @Test
  fun `a default expression is evaluated only when its argument is absent`() {
    // Kotlin's rule, and the reason the selection cannot be "compute every default, then pick": a defaulted
    // `Injekt.get()` / `Counter.bump()` must not run for a supplied argument. The oracle is again kotlinc: the
    // counter delta its bridge produces, compared with ours.
    val app = compile("effect", corpus)
    val counter = app.loader.loadClass("demo.Counter")
    val read = { counter.getDeclaredMethod("getN").invoke(null) as Int }
    val reset = { counter.getDeclaredMethod("setN", Int::class.javaPrimitiveType).invoke(null, 0) }
    val cls = app.loader.loadClass("demo.Effect")

    for (mask in 0..3) {
      reset()
      kotlincDefaultCtor(cls, 1).newInstance(1, 2, mask, null)
      val kotlincRuns = read()

      reset()
      val carrier = cls.declaredConstructors.first { it.parameterTypes.size == 2 }
        .also { it.isAccessible = true }.newInstance(-71, -72)
      maskedHelper(app, cls, "demo/Effect_INTERP", 1).invoke(null, carrier, 1, 2, mask, null)
      val helperRuns = read()

      assertEquals("mask=$mask: the default must run exactly as often as kotlinc runs it", kotlincRuns, helperRuns)
    }
    // Non-vacuous: kotlinc does run it for one of those masks and doesn't for another, so the equality above
    // compares two different values, not 0 with 0.
    reset()
    kotlincDefaultCtor(cls, 1).newInstance(1, 2, 0, null)
    assertEquals(0, read())
    reset()
    kotlincDefaultCtor(cls, 1).newInstance(1, 2, 1, null)
    assertEquals(1, read())
  }

  @Test
  fun `the mask word split holds past 32 parameters`() {
    val app = compile("wide", wideCorpus)
    val cls = app.loader.loadClass("demo.Wide")
    // kotlinc's own word count is the oracle: read it off the `$default` ctor's descriptor.
    val marker = app.loader.loadClass("kotlin.jvm.internal.DefaultConstructorMarker")
    val words = cls.declaredConstructors
      .filter { it.parameterTypes.lastOrNull() == marker }
      .maxOf { it.parameterTypes.size } - WIDE_N - 1
    assertEquals("kotlinc emits ceil(n/32) mask words for $WIDE_N params", 2, words)

    val args = List<Any?>(WIDE_N) { it }
    val poison = List<Any?>(WIDE_N) { -7000 - it }
    // Patterns that straddle the boundary: the last bit of word 0 (index 31, `1 shl 31` =
    // Int.MIN_VALUE) and the first of word 1 (index 32). An off-by-one in `index / 32` or a missing
    // second word puts these on the wrong side.
    val patterns = listOf(
      listOf(0, 0),
      listOf(-1, -1),
      listOf(1 shl 31, 1),
      listOf(1 shl 31 or 1, 1 shl 7),
      listOf(0, -1),
      listOf(-1, 0),
      listOf(0b1010101, 0b1100),
    )
    for (masks in patterns) {
      val (expected, actual) = differential(app, "demo.Wide", "demo/Wide_INTERP", args, masks, poison)
      assertEquals("masks=$masks", expected, actual)
    }
  }

  // ── Bytecode pins ─────────────────────────────────────────────────────────────────────────────

  /** `(local slot of the mask word, bit constant)` for every `IAND` guard, in encounter order. */
  private fun maskGuards(m: MethodNode): List<Pair<Int, Int>> {
    val out = ArrayList<Pair<Int, Int>>()
    val insns = m.instructions.toArray()
    for ((i, insn) in insns.withIndex()) {
      if (insn.opcode != Opcodes.IAND) continue
      // `ILOAD <maskSlot>` then the bit constant, then IAND: the shape kotlinc emits and the shape
      // `irCallOp(intAndSymbol, ...)` lowers to.
      val load = insns.getOrNull(i - 2) as? VarInsnNode ?: continue
      if (load.opcode != Opcodes.ILOAD) continue
      val bit = when (val c = insns[i - 1]) {
        is LdcInsnNode -> c.cst as? Int
        is IntInsnNode -> c.operand
        is InsnNode -> if (c.opcode in Opcodes.ICONST_0..Opcodes.ICONST_5) c.opcode - Opcodes.ICONST_0 else null
        else -> null
      } ?: continue
      out += load.`var` to bit
    }
    return out
  }

  @Test
  fun `the mask bits the helper tests are exactly the bits kotlinc's bridge tests`() {
    for ((label, source, cls, sibling, n) in listOf(
      Corpus("sketch", corpus, "demo/Sketch", "demo/Sketch_INTERP", 8),
      Corpus("wide", wideCorpus, "demo/Wide", "demo/Wide_INTERP", WIDE_N),
    )) {
      val app = compile("bits-$label", source)
      val loaded = app.loader.loadClass(cls.replace('/', '.'))
      val words = if (n > 32) 2 else 1
      val ctor = kotlincDefaultCtor(loaded, words)
      val ctorDesc = "(" + ctor.parameterTypes.joinToString("") { Type.getDescriptor(it) } + ")V"

      val oracle = maskGuards(methodNode(app, cls, "<init>", ctorDesc))
      val helper = maskGuards(methodNode(app, sibling, "hotswanInit", "(L$cls;" + ctorDesc.removePrefix("(")))

      // Directly comparable: the helper's `self` and the ctor's `this` both occupy slot 0, so every parameter
      // (and therefore every mask word) lands on the same local index in both methods.
      assertEquals("$label: the helper must decode the same bits, from the same mask words", oracle, helper)
      assertTrue("$label: the oracle itself must be non-empty", oracle.isNotEmpty())
    }
  }

  @Test
  fun `the helper loads the passed argument on the branch the mask says was supplied`() {
    // The half that "decodes the mask" alone does not prove: the `else` arm must actually read the parameter.
    // Slots come from the descriptor, never from the bytecode being checked.
    val app = compile("selects", corpus)
    val cls = app.loader.loadClass("demo.Sketch")
    val ctor = kotlincDefaultCtor(cls, 1)
    val desc = "(" + ctor.parameterTypes.joinToString("") { Type.getDescriptor(it) } + ")V"
    val helper = methodNode(app, "demo/Sketch_INTERP", "hotswanInit", "(Ldemo/Sketch;" + desc.removePrefix("("))

    val argTypes = Type.getArgumentTypes(desc)
    val loaded = helper.instructions.toArray().filterIsInstance<VarInsnNode>()
      .filter { it.opcode in listOf(Opcodes.ILOAD, Opcodes.FLOAD, Opcodes.ALOAD, Opcodes.LLOAD, Opcodes.DLOAD) }
      .map { it.`var` }.toSet()

    // Slot 0 is `self`; the first parameter starts at 1 and each takes its own width.
    var slot = 1
    val slotOf = IntArray(argTypes.size)
    for ((i, t) in argTypes.withIndex()) {
      slotOf[i] = slot
      slot += t.size
    }

    // Indices 1..7 of `Sketch` are the defaulted ones (0 = `seed`, undefaulted).
    for (i in 1..7) {
      assertTrue(
        "the helper never reads parameter $i (slot ${slotOf[i]}), so a supplied argument cannot " +
          "reach the field — the exact defect this test guards against",
        slotOf[i] in loaded,
      )
    }
  }

  // ── The other two tails must not decode a mask ────────────────────────────────────────────────

  @Test
  fun `only the masked tail decodes a mask - NONE and MARKER_ONLY stay pass-through`() {
    val app = compile("tails", corpus)
    // `Badge(label: String, accent: Tint, rank: Int = 3)` (Tint is a value class) gets all three tails.
    val descs = helperDescriptors(app, "demo/Badge_INTERP")
    val none = "(Ldemo/Badge;Ljava/lang/String;JI)V"
    val markerOnly = "(Ldemo/Badge;Ljava/lang/String;JILkotlin/jvm/internal/DefaultConstructorMarker;)V"
    val masked = "(Ldemo/Badge;Ljava/lang/String;JIILkotlin/jvm/internal/DefaultConstructorMarker;)V"
    assertEquals(listOf(none, markerOnly, masked).sorted(), descs)

    assertEquals(
      "the NONE tail carries no bitmask and must decode nothing",
      emptyList<Pair<Int, Int>>(),
      maskGuards(helperNode(app, "demo/Badge_INTERP", none)),
    )
    assertEquals(
      "MARKER_ONLY is the value-class no-mask \$default ctor — its call site passes the REAL " +
        "argument, so decoding anything there would drop it",
      emptyList<Pair<Int, Int>>(),
      maskGuards(helperNode(app, "demo/Badge_INTERP", markerOnly)),
    )
    assertNotEquals(
      "…while the masked tail on the SAME class does decode, which is what makes the gating real " +
        "rather than incidental",
      emptyList<Pair<Int, Int>>(),
      maskGuards(helperNode(app, "demo/Badge_INTERP", masked)),
    )
  }

  @Test
  fun `MARKER_ONLY still passes an explicitly supplied value through`() {
    // `Badge("x", Tint(5), rank = 9)` lowers to the no-mask `$default` ctor, which carries the real 9. Reading a
    // default there would render it as 3.
    val app = compile("markeronly", corpus)
    val cls = app.loader.loadClass("demo.Badge")
    val marker = app.loader.loadClass("kotlin.jvm.internal.DefaultConstructorMarker")
    val ctor = cls.declaredConstructors.first {
      it.parameterTypes.size == 4 && it.parameterTypes.last() == marker
    }.also { it.isAccessible = true }
    val expected = fieldsOf(ctor.newInstance("x", 5L, 9, null))

    val carrier = cls.declaredConstructors.first { it.parameterTypes.size == 3 }
      .also { it.isAccessible = true }.newInstance("POISON", -1L, -71)
    val sibling = app.loader.loadClass("demo.Badge_INTERP")
    val helper = sibling.declaredMethods.first {
      isHelper(it.name) &&
        Type.getMethodDescriptor(it) ==
        "(Ldemo/Badge;Ljava/lang/String;JILkotlin/jvm/internal/DefaultConstructorMarker;)V"
    }.also { it.isAccessible = true }
    helper.invoke(null, carrier, "x", 5L, 9, null)

    assertEquals(expected, fieldsOf(carrier))
    assertEquals(9, fieldsOf(carrier)["rank"])
  }

  private data class Corpus(
    val label: String,
    val source: String,
    val cls: String,
    val sibling: String,
    val n: Int,
  )

  private companion object {
    /** Past 32, so kotlinc splits the bitmask across two `int` words. */
    const val WIDE_N = 40
  }
}
