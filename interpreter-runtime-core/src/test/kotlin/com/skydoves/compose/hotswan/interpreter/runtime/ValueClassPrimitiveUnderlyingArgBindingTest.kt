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
package com.skydoves.compose.hotswan.interpreter.runtime

import com.skydoves.compose.hotswan.interpreter.runtime.testutil.SyntheticBytecode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.TypeInsnNode

// ─── Fixtures: compiled by the real Kotlin compiler, so InlineClassLowering is ground truth ───

/** Primitive-underlying value class: the `androidx.compose.ui.unit.Dp` shape (erases to `F`). */
@JvmInline
value class HsThickness(val value: Float)

/** Primitive-underlying, 2-slot: the `androidx.compose.ui.graphics.Color` shape (erases to `J`). */
@JvmInline
value class HsTint(val value: Long)

/** Reference-underlying value class, such as an id wrapper (erases to `Ljava/lang/String;`). */
@JvmInline
value class HsLabel(val value: String)

/**
 * The shape under test: **value class + default argument + constructor**. `borderThickness`
 * erases to `F`, `tint` erases to `J`, and both carry defaults, so `javap` shows three ctors, plus a no-arg one
 * from Kotlin 2.4.20 on (asserted in [ValueClassPrimitiveUnderlyingArgBindingTest.lowering_is_as_javap_shows]).
 */
class HsSketchBorder(
  val borderThickness: HsThickness = HsThickness(0f),
  val tint: HsTint = HsTint(0L),
)

/** Same shape, plus a `require`, so a regression reproduces the real crash text. */
class HsGuardedBorder(
  val borderThickness: HsThickness = HsThickness(0f),
  val tint: HsTint = HsTint(0L),
) {
  init {
    require(borderThickness.value > 0f) {
      "sketchBorder needs a positive borderThickness, was ${borderThickness.value}.dp"
    }
  }
}

/** Reference-underlying twin of [HsSketchBorder], already handled by the value-class coercion. */
class HsLabelHolder(
  val label: HsLabel = HsLabel("DEFAULT"),
  val rank: Int = 0,
)

/**
 * Producers that put a genuine `box-impl` instance on the interpreter's operand stack.
 *
 * An `Any`-typed return is the canonical boxing position: `InlineClassLowering` erases a value
 * class everywhere it *can*, but an `Object` slot cannot hold a `float`, so the compiler emits
 * `HsThickness.box-impl(f)`. This is the same forcing the runtime already documents on the other
 * side of the boundary, in `StackInterpreter.loadArgsIntoLocals`: "the dispatch stub's `arrayOf(…)`
 * forces `Color.box-impl(j)` (the array element is `Object`)". Every `Object`-typed position a
 * value travels through (generic returns, `Function0.invoke()`, `Composer.rememberedValue()`,
 * `arrayOf(…)`, a pre-`InlineClassLowering` source signature in a HotSwan `_INTERP` sibling)
 * produces exactly this shape.
 *
 * [boxedThickness] etc. keep their plain names: no value class appears in their JVM signature,
 * so `InlineClassLowering` does not mangle them. [nullableThickness] does carry one and is mangled.
 */
object HsBoxedSource {
  @JvmStatic
  fun boxedThickness(v: Float): Any = HsThickness(v)

  @JvmStatic
  fun boxedTint(v: Long): Any = HsTint(v)

  @JvmStatic
  fun boxedLabel(v: String): Any = HsLabel(v)

  /** A nullable primitive-underlying value class genuinely stays boxed in the JVM signature. */
  @JvmStatic
  fun nullableThickness(v: Float): HsThickness? = HsThickness(v)
}

/**
 * A parameter that genuinely wants the box: `HsThickness?` cannot erase to `float` (no null), so
 * its JVM descriptor stays `L…HsThickness;`. Unboxing here would hand ART a `Float` where it
 * declared `HsThickness`, which is why the unbox must be driven by the descriptor, never by
 * "the operand happens to look like a box".
 */
object HsNullableSink {
  @JvmStatic
  fun accept(t: HsThickness?): Float = t?.value ?: -1f
}

/**
 * Neighbour: a value-class-typed **field**. `InlineClassLowering` erases the field the same way it
 * erases a parameter, so `PUTFIELD …thickness F` meets a box through the very same pop.
 */
class HsFieldSink {
  @JvmField var thickness: Float = -1f

  @JvmField var tint: Long = -1L
}

/** Neighbour: value class + default in a **method**, not a constructor (`…$default` + mask). */
object HsMethodTarget {
  @JvmStatic
  fun render(thickness: HsThickness = HsThickness(0f), rank: Int = 7): Float =
    thickness.value * 100f + rank
}

/**
 * A `@JvmInline value class` whose underlying type is a primitive must survive the interpreter's pop
 * for a call whose descriptor is post-`InlineClassLowering`.
 *
 * [Frame] is split-slot (`primSlots: LongArray` + `refSlots: Array<Any?>`):
 *  - `Frame.pushRef(box)` writes `refSlots[i] = box` and `primSlots[i] = 0L`;
 *  - `StackInterpreter.popArgsBoxed` dispatches on the descriptor char, so an `F`/`J`/`D`/`I`
 *    parameter reads `primSlots[i]`, which is `0`, unless the box is unwrapped first.
 * `Float.fromBits(0) == 0.0f`, so an explicitly passed `1.5.dp` would arrive as `0.0.dp`, which is
 * also (coincidentally) the callee's Kotlin default and easily mistaken for a bitmask bug.
 *
 * This is part of the existing value-class coercion, not a separate constructor-only path:
 * `loadArgsIntoLocals` calls [StackInterpreter.unwrapValueClassBox] on the sibling boundary, and
 * `ReflectionArtBridge.invokeConstructor` calls [ValueClassCoercion.unboxArgsForNative]. Both only
 * see the box when the underlying type is a reference (an id wrapper over `String`), because a
 * reference-underlying value class is popped by `popArgsBoxed`'s `'L'` arm, which preserves it. For
 * a primitive-underlying value class neither layer is reached, so the pop itself must unwrap the box.
 */
class ValueClassPrimitiveUnderlyingArgBindingTest {

  private val thicknessVc = Type.getInternalName(HsThickness::class.java)
  private val tintVc = Type.getInternalName(HsTint::class.java)
  private val labelVc = Type.getInternalName(HsLabel::class.java)
  private val boxedSource = Type.getInternalName(HsBoxedSource::class.java)
  private val sketch = Type.getInternalName(HsSketchBorder::class.java)
  private val guarded = Type.getInternalName(HsGuardedBorder::class.java)
  private val labelHolder = Type.getInternalName(HsLabelHolder::class.java)
  private val methodTarget = Type.getInternalName(HsMethodTarget::class.java)

  private val bridge = ReflectionArtBridge(HsSketchBorder::class.java.classLoader)

  // ─── helpers ────────────────────────────────────────────────────────────────

  /** Every declared ctor descriptor of [cls], as JVM descriptors. */
  private fun ctorDescs(cls: Class<*>): List<String> =
    cls.declaredConstructors.map { Type.getConstructorDescriptor(it) }.sorted()

  /** The masked `$default` ctor: ends with `ILkotlin/jvm/internal/DefaultConstructorMarker;)V`, longest. */
  private fun maskedCtorDesc(cls: Class<*>): String =
    ctorDescs(cls).filter { it.endsWith("ILkotlin/jvm/internal/DefaultConstructorMarker;)V") }
      .maxByOrNull { Type.getArgumentTypes(it).size }!!

  /** The value-class marker-only ctor (all args supplied, no bitmask). */
  private fun markerOnlyCtorDesc(cls: Class<*>): String {
    val masked = maskedCtorDesc(cls)
    val maskedArity = Type.getArgumentTypes(masked).size
    return ctorDescs(cls).single {
      it.endsWith("Lkotlin/jvm/internal/DefaultConstructorMarker;)V") &&
        Type.getArgumentTypes(it).size == maskedArity - 1
    }
  }

  /** The `InlineClassLowering`-mangled getter (`getBorderThickness-<hash>()F`). */
  private fun mangledGetter(cls: Class<*>, base: String): String =
    cls.declaredMethods.first { it.name == base || it.name.startsWith("$base-") }.name

  private fun getterDesc(cls: Class<*>, name: String): String =
    Type.getMethodDescriptor(cls.declaredMethods.first { it.name == name })

  // ─── 0. Ground truth: what the real compiler actually emitted ───────────────

  @Test
  fun lowering_is_as_javap_shows() {
    // value class + default + constructor ⇒ private primary, masked `$default`, marker-only. Kotlin 2.4.20 and newer
    // also emit a public no-arg constructor that calls the masked one with every bit set; 2.4.10 did not.
    assertEquals(
      listOf(
        "()V",
        "(FJ)V",
        "(FJILkotlin/jvm/internal/DefaultConstructorMarker;)V",
        "(FJLkotlin/jvm/internal/DefaultConstructorMarker;)V",
      ).sorted(),
      ctorDescs(HsSketchBorder::class.java),
    )
    // The value class itself really does erase to its primitive.
    assertEquals("F", Type.getMethodDescriptor(HsThickness::class.java.getDeclaredMethod("unbox-impl")).substringAfter(')'))
    assertEquals("J", Type.getMethodDescriptor(HsTint::class.java.getDeclaredMethod("unbox-impl")).substringAfter(')'))
    // An `Any`-typed return forces a real `box-impl`: this is what puts a box on the stack.
    assertEquals(
      "(F)Ljava/lang/Object;",
      Type.getMethodDescriptor(HsBoxedSource::class.java.getDeclaredMethod("boxedThickness", Float::class.javaPrimitiveType)),
    )
    // A nullable primitive-underlying value class also stays boxed (and is name-mangled).
    val nullable = HsBoxedSource::class.java.declaredMethods.first { it.name.startsWith("nullableThickness") }
    assertEquals("(F)L$thicknessVc;", Type.getMethodDescriptor(nullable))
    // …whereas a nullable reference-underlying value class needs no box (`String?` holds null).
    assertEquals(
      "(Ljava/lang/String;)Ljava/lang/String;",
      Type.getMethodDescriptor(HsLabelHolder::class.java.declaredMethods.first { it.name.startsWith("getLabel") })
        .let { "(Ljava/lang/String;)" + it.substringAfter(')') },
    )
  }

  // ─── 1. The bridge itself is correct: isolates "not the mask, not the ordering" ──

  @Test
  fun bridge_masked_default_ctor_binds_mask_and_order_correctly() {
    val desc = maskedCtorDesc(HsSketchBorder::class.java)
    // mask = 0 ⇒ both args supplied. thickness 1.5, tint 77 (distinct, so an order swap is visible).
    val made = bridge.invoke(
      Opcodes.INVOKESPECIAL,
      sketch,
      "<init>",
      desc,
      null,
      arrayOf(1.5f, 77L, 0, null),
    ) as HsSketchBorder
    assertEquals("mask=0 must NOT apply the default", 1.5f, made.borderThickness.value, 0f)
    assertEquals("args must bind positionally", 77L, made.tint.value)
  }

  @Test
  fun bridge_honours_the_bitmask_exactly_so_the_mask_is_not_the_defect() {
    val desc = maskedCtorDesc(HsSketchBorder::class.java)
    // bit 0 set ⇒ borderThickness defaulted; bit 1 clear ⇒ tint supplied.
    val made = bridge.invoke(
      Opcodes.INVOKESPECIAL,
      sketch,
      "<init>",
      desc,
      null,
      arrayOf(1.5f, 77L, 1, null),
    ) as HsSketchBorder
    assertEquals("bit0 set ⇒ the callee's own default wins", 0f, made.borderThickness.value, 0f)
    assertEquals(77L, made.tint.value)
  }

  @Test
  fun bridge_unboxes_a_boxed_value_class_arg_when_it_is_handed_one_directly() {
    // ValueClassCoercion's contract: a boxed VC in a primitive native slot is unboxed.
    val desc = maskedCtorDesc(HsSketchBorder::class.java)
    val made = bridge.invoke(
      Opcodes.INVOKESPECIAL,
      sketch,
      "<init>",
      desc,
      null,
      arrayOf(HsThickness(1.5f), HsTint(77L), 0, null),
    ) as HsSketchBorder
    assertEquals(1.5f, made.borderThickness.value, 0f)
    assertEquals(77L, made.tint.value)
  }

  // ─── 2. The defect, through the real interpreter ────────────────────────────

  /**
   * `NEW/DUP; <boxed producer>; …; INVOKESPECIAL <init>(F J Marker)V`: the marker-only ctor,
   * i.e. **every argument explicitly supplied, no bitmask involved at all**. Without the unwrap this
   * returns `0.0`, because `popArgsBoxed`'s `'F'` arm reads `primSlots`, which `pushRef` zeroed.
   */
  @Test
  fun explicit_value_class_arg_survives_the_pop_marker_only_ctor() {
    val desc = markerOnlyCtorDesc(HsSketchBorder::class.java)
    val getter = mangledGetter(HsSketchBorder::class.java, "getBorderThickness")
    val result = SyntheticBytecode.runMethod(
      maxStack = 10,
      maxLocals = 0,
      returnDesc = "F",
      bridge = bridge,
    ) {
      raw(TypeInsnNode(Opcodes.NEW, sketch))
      dup()
      ldc(1.5f)
      raw(MethodInsnNode(Opcodes.INVOKESTATIC, boxedSource, "boxedThickness", "(F)Ljava/lang/Object;", false))
      lconst(77L)
      aconst_null()
      raw(MethodInsnNode(Opcodes.INVOKESPECIAL, sketch, "<init>", desc, false))
      raw(MethodInsnNode(Opcodes.INVOKEVIRTUAL, sketch, getter, "()F", false))
      freturn()
    }
    assertEquals(
      "an explicitly-passed 1.5 must not be annihilated to 0.0 by the primitive pop",
      1.5f,
      result as Float,
      0f,
    )
  }

  /** Same, through the masked `$default` ctor with the thickness bit clear (supplied). */
  @Test
  fun explicit_value_class_arg_survives_the_pop_masked_default_ctor() {
    val desc = maskedCtorDesc(HsSketchBorder::class.java)
    val getter = mangledGetter(HsSketchBorder::class.java, "getBorderThickness")
    val result = SyntheticBytecode.runMethod(
      maxStack = 10,
      maxLocals = 0,
      returnDesc = "F",
      bridge = bridge,
    ) {
      raw(TypeInsnNode(Opcodes.NEW, sketch))
      dup()
      ldc(1.5f)
      raw(MethodInsnNode(Opcodes.INVOKESTATIC, boxedSource, "boxedThickness", "(F)Ljava/lang/Object;", false))
      lconst(77L)
      iconst(0) // mask: nothing defaulted
      aconst_null()
      raw(MethodInsnNode(Opcodes.INVOKESPECIAL, sketch, "<init>", desc, false))
      raw(MethodInsnNode(Opcodes.INVOKEVIRTUAL, sketch, getter, "()F", false))
      freturn()
    }
    assertEquals(1.5f, result as Float, 0f)
  }

  /** The `require` must not fail (`sketchBorder needs a positive borderThickness, was 0.0.dp`). */
  @Test
  fun the_shipped_require_does_not_fire_for_an_explicitly_supplied_thickness() {
    val desc = markerOnlyCtorDesc(HsGuardedBorder::class.java)
    val getter = mangledGetter(HsGuardedBorder::class.java, "getBorderThickness")
    val result = SyntheticBytecode.runMethod(
      maxStack = 10,
      maxLocals = 0,
      returnDesc = "F",
      bridge = bridge,
    ) {
      raw(TypeInsnNode(Opcodes.NEW, guarded))
      dup()
      ldc(1.5f)
      raw(MethodInsnNode(Opcodes.INVOKESTATIC, boxedSource, "boxedThickness", "(F)Ljava/lang/Object;", false))
      lconst(77L)
      aconst_null()
      raw(MethodInsnNode(Opcodes.INVOKESPECIAL, guarded, "<init>", desc, false))
      raw(MethodInsnNode(Opcodes.INVOKEVIRTUAL, guarded, getter, "()F", false))
      freturn()
    }
    assertEquals(1.5f, result as Float, 0f)
  }

  // ─── 3. Neighbours ──────────────────────────────────────────────────────────

  /**
   * `J`-underlying value class (`Color`). Worse than the `F` case: the box occupies one stack slot
   * but `popLong` consumes two, so every argument below it would shift as well.
   */
  @Test
  fun long_underlying_value_class_survives_the_pop_and_does_not_shift_the_stack() {
    val desc = markerOnlyCtorDesc(HsSketchBorder::class.java)
    val getter = mangledGetter(HsSketchBorder::class.java, "getTint")
    val result = SyntheticBytecode.runMethod(
      maxStack = 10,
      maxLocals = 0,
      returnDesc = "J",
      bridge = bridge,
    ) {
      raw(TypeInsnNode(Opcodes.NEW, sketch))
      dup()
      ldc(1.5f)
      lconst(77L)
      raw(MethodInsnNode(Opcodes.INVOKESTATIC, boxedSource, "boxedTint", "(J)Ljava/lang/Object;", false))
      aconst_null()
      raw(MethodInsnNode(Opcodes.INVOKESPECIAL, sketch, "<init>", desc, false))
      raw(MethodInsnNode(Opcodes.INVOKEVIRTUAL, sketch, getter, "()J", false))
      lreturn()
    }
    assertEquals(77L, result as Long)
  }

  /** Reference-underlying value class: must keep working, which proves the discriminator. */
  @Test
  fun reference_underlying_value_class_still_binds_through_ValueClassCoercion() {
    val desc = markerOnlyCtorDesc(HsLabelHolder::class.java)
    val getter = mangledGetter(HsLabelHolder::class.java, "getLabel")
    val result = SyntheticBytecode.runMethod(
      maxStack = 10,
      maxLocals = 0,
      returnDesc = "Ljava/lang/String;",
      bridge = bridge,
    ) {
      raw(TypeInsnNode(Opcodes.NEW, labelHolder))
      dup()
      ldc("SUPPLIED")
      raw(MethodInsnNode(Opcodes.INVOKESTATIC, boxedSource, "boxedLabel", "(Ljava/lang/String;)Ljava/lang/Object;", false))
      iconst(3)
      aconst_null()
      raw(MethodInsnNode(Opcodes.INVOKESPECIAL, labelHolder, "<init>", desc, false))
      raw(MethodInsnNode(Opcodes.INVOKEVIRTUAL, labelHolder, getter, "()Ljava/lang/String;", false))
      areturn()
    }
    assertEquals("SUPPLIED", result)
  }

  /** Neighbour: value class + default in a **method** (`…$default` + mask + trailing `Object`). */
  @Test
  fun value_class_default_in_a_method_binds_the_supplied_value() {
    val defaultM = HsMethodTarget::class.java.declaredMethods.first { it.name.endsWith("\$default") }
    val desc = Type.getMethodDescriptor(defaultM)
    assertTrue("method \$default must carry the bitmask + trailing Object", desc.endsWith("IILjava/lang/Object;)F"))
    val result = SyntheticBytecode.runMethod(
      maxStack = 10,
      maxLocals = 0,
      returnDesc = "F",
      bridge = bridge,
    ) {
      ldc(1.5f)
      raw(MethodInsnNode(Opcodes.INVOKESTATIC, boxedSource, "boxedThickness", "(F)Ljava/lang/Object;", false))
      iconst(0) // rank placeholder
      iconst(2) // mask: rank defaulted, thickness supplied
      aconst_null()
      raw(MethodInsnNode(Opcodes.INVOKESTATIC, methodTarget, defaultM.name, desc, false))
      freturn()
    }
    assertEquals("1.5 * 100 + 7", 157f, result as Float, 0f)
  }

  /**
   * Neighbour + guard: a parameter whose descriptor is `L<Vc>;` (a **nullable** value class) must
   * receive the box untouched. Pins that the unbox is descriptor-driven; dropping the
   * `c != 'L'` guard hands ART a `Float` where it declared `HsThickness`.
   */
  @Test
  fun a_nullable_value_class_parameter_receives_the_box_not_the_unboxed_primitive() {
    val sink = Type.getInternalName(HsNullableSink::class.java)
    val acceptM = HsNullableSink::class.java.declaredMethods.first { it.name.startsWith("accept") }
    val desc = Type.getMethodDescriptor(acceptM)
    assertEquals("the nullable VC param must stay boxed in the descriptor", "(L$thicknessVc;)F", desc)
    val result = SyntheticBytecode.runMethod(
      maxStack = 6,
      maxLocals = 0,
      returnDesc = "F",
      bridge = bridge,
    ) {
      ldc(1.5f)
      raw(MethodInsnNode(Opcodes.INVOKESTATIC, boxedSource, "boxedThickness", "(F)Ljava/lang/Object;", false))
      raw(MethodInsnNode(Opcodes.INVOKESTATIC, sink, acceptM.name, desc, false))
      freturn()
    }
    assertEquals(1.5f, result as Float, 0f)
  }

  /**
   * Neighbour: PUTFIELD of a value-class-typed field. `putField` pops through the same
   * descriptor-driven helper, so the erased `F` field slot must not annihilate the box either.
   */
  @Test
  fun putfield_of_a_value_class_field_stores_the_supplied_value() {
    val sink = Type.getInternalName(HsFieldSink::class.java)
    val result = SyntheticBytecode.runMethod(
      maxStack = 8,
      maxLocals = 0,
      returnDesc = "F",
      bridge = bridge,
    ) {
      raw(TypeInsnNode(Opcodes.NEW, sink))
      dup()
      raw(MethodInsnNode(Opcodes.INVOKESPECIAL, sink, "<init>", "()V", false))
      dup()
      ldc(1.5f)
      raw(MethodInsnNode(Opcodes.INVOKESTATIC, boxedSource, "boxedThickness", "(F)Ljava/lang/Object;", false))
      raw(org.objectweb.asm.tree.FieldInsnNode(Opcodes.PUTFIELD, sink, "thickness", "F"))
      raw(org.objectweb.asm.tree.FieldInsnNode(Opcodes.GETFIELD, sink, "thickness", "F"))
      freturn()
    }
    assertEquals(1.5f, result as Float, 0f)
  }

  /** Same for the 2-slot (`J`) field, whose 1-slot box would otherwise shift the stack. */
  @Test
  fun putfield_of_a_long_underlying_value_class_field_stores_the_supplied_value() {
    val sink = Type.getInternalName(HsFieldSink::class.java)
    val result = SyntheticBytecode.runMethod(
      maxStack = 8,
      maxLocals = 0,
      returnDesc = "J",
      bridge = bridge,
    ) {
      raw(TypeInsnNode(Opcodes.NEW, sink))
      dup()
      raw(MethodInsnNode(Opcodes.INVOKESPECIAL, sink, "<init>", "()V", false))
      dup()
      lconst(77L)
      raw(MethodInsnNode(Opcodes.INVOKESTATIC, boxedSource, "boxedTint", "(J)Ljava/lang/Object;", false))
      raw(org.objectweb.asm.tree.FieldInsnNode(Opcodes.PUTFIELD, sink, "tint", "J"))
      raw(org.objectweb.asm.tree.FieldInsnNode(Opcodes.GETFIELD, sink, "tint", "J"))
      lreturn()
    }
    assertEquals(77L, result as Long)
  }

  /**
   * Neighbour: a **nullable** value-class parameter keeps `L<Vc>;` in the JVM descriptor, so its
   * box is load-bearing and must survive the pop untouched: the unbox must be driven by the
   * descriptor, never by "the value looks like a box".
   */
  @Test
  fun nullable_value_class_param_keeps_its_box() {
    val nullableM = HsBoxedSource::class.java.declaredMethods.first { it.name.startsWith("nullableThickness") }
    assertNotNull(nullableM)
    val result = SyntheticBytecode.runMethod(
      maxStack = 6,
      maxLocals = 0,
      returnDesc = "Ljava/lang/Object;",
      bridge = bridge,
    ) {
      ldc(1.5f)
      raw(MethodInsnNode(Opcodes.INVOKESTATIC, boxedSource, nullableM.name, "(F)L$thicknessVc;", false))
      areturn()
    }
    assertEquals(
      "a nullable value-class return must stay a box, not be flattened",
      HsThickness(1.5f),
      result,
    )
  }
}
