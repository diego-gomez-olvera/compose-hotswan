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
import org.jetbrains.org.objectweb.asm.Type
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy

/**
 * ## The dispatch-stub shape corpus: one declaration per emitted stub shape, executed.
 *
 * ### Why this exists
 *
 * A rewritten getter returning `@Composable (A, B) -> Unit` that emits
 * `TypeIntrinsics.beforeCheckcastToFunctionOfArity(v, 4)` renders a blank screen, because that probe answers
 * with the lowest `FunctionN` a value implements: 2, for every `ComposableLambdaImpl`. A compile-only gate over
 * sample apps cannot catch that unless one of them happens to contain a function-type-returning getter.
 *
 * This class removes that dependency. It compiles one synthetic corpus (one declaration per shape the dispatch
 * machinery handles) with the real Compose plugin plus the shipped hotswan plugin, and then runs every stub it
 * emitted. `assembleDebug` passing proves nothing about whether a stub works: the arity defect compiles
 * perfectly and fails at first composition. Execution is the only witness.
 *
 * ### The claims, each a separate failure mode
 *
 *  1. [`every rewritten member hands the interpreter's value straight back`]: the generalisation of the arity
 *     bug. A stand-in interpreter returns a canonical value for each stub's JVM return type; the value must come
 *     back out. Every `kotlin.FunctionN` return is fed a real `ComposableLambdaImpl`, so the symptom is
 *     reproduced at every arity the corpus contains.
 *  2. [`a non-null return still rejects a null, and a nullable one still accepts it`]: the guard the arity
 *     carve-out has to reconstruct (`IMPLICIT_CAST` drops `Intrinsics.checkNotNull` along with the probe).
 *     Asserted by execution and cross-checked against the emitted bytecode, so neither half can drift without
 *     the other noticing.
 *  3. [`the corpus's rewritten set is exactly this`]: set equality over the members that got a stub. Catches
 *     over-admission (a refusal branch breaking) and coverage evaporation (a shape quietly going native, which
 *     would make claims 1-2 vacuous for it without failing anything).
 *  4. [`no dispatch stub anywhere carries the function-arity probe`]: a blanket over every stub body in every
 *     emitted class, including the `_INTERP` siblings. This covers the two emission sites claims 1-2 cannot
 *     reach by execution: the `buildValueClassBox` leaf cast and the `super#` trampoline.
 *  5. [`every dispatch stub has a sibling of the same JVM signature`]: the rewrite-set is a subset of the
 *     sibling-set. An orphan stub is a "class not registered" blank screen, the same user-visible symptom from a
 *     different cause.
 *
 * ### Cost
 *
 * One real-Compose compile for the whole class (cached in [corpus]); every test reads the same output. Adding a
 * shape adds source lines, not compiles. No device, no network, no Gradle sub-build, no sleeps, nothing
 * order-dependent: the corpus is compiled into a fresh temp dir and every assertion is a pure function of the
 * emitted bytes.
 *
 * ### What this does not cover (see the class-level gates that own those)
 *
 *  - Class-level refusals (framework subclass, `@HotPathArt`, `excludePatterns`, Parcelable `object`,
 *    external-super `super.` calls): `StructuralRefusalTest` / `FailSafeGuardTest` / `AdapterExclusionCensusTest`.
 *  - Constructor-helper shapes (`init{}`, defaults, delegation): `CtorHelper*Test` / `CtorArityLadderTest`.
 *  - Multi-field `@JvmInline value class` returns: not enabled by default in the pinned Kotlin, so the corpus
 *    cannot contain one; `DispatchBodyBuilder.nonNullableValueClassOrNull` refuses them by representation and
 *    they fall to the plain cast.
 *  - `context(...)` parameters: they need an opt-in compiler flag, and post-lowering they erase to the same
 *    `kotlin.FunctionN` classifier an extension receiver produces, which `retComposableExt` covers.
 *  - `kotlin.Function22` and above: outside `JvmDescriptors`' 0..22 arity window on one side and above
 *    `ComposableLambda`'s `Function21` ceiling on the other, so no canonical value exists to feed it.
 *  - Whether the interpreter itself produces the right value: this drives a stand-in. The runtime half is
 *    `:interpreter-runtime-core`'s own suite.
 */
class DispatchStubShapeCorpusTest {

  // ── 1. The value round-trip ───────────────────────────────────────────────────────────────────────

  @Test fun `every rewritten member hands the interpreter's value straight back`() {
    val driven = mutableListOf<String>()
    for (stub in corpus.userStubs) {
      val m = corpus.reflect(stub)
      if (m.returnType == java.lang.Void::class.java) continue // only null inhabits it; claim 2 owns it
      val expected = if (m.returnType == Void.TYPE) Unit else corpus.sampleFor(stub, m.returnType)
      corpus.plantHandler { expected }
      val args = m.parameterTypes.map { corpus.sample(it) }.toTypedArray()

      val actual = try {
        m.invoke(corpus.receiverFor(m), *args)
      } catch (e: InvocationTargetException) {
        throw AssertionError(
          "${stub.key}: the stub must hand the interpreter's ${expected?.javaClass?.name} straight " +
            "back, but threw ${e.targetException}. This is the blank-screen failure, in " +
            "whatever shape ${stub.key} is.",
          e.targetException,
        )
      }

      when {
        m.returnType == Void.TYPE -> assertNull("${stub.key}: a Unit stub must return nothing", actual)
        m.returnType.isPrimitive -> assertEquals("${stub.key}: primitive value must survive", expected, actual)
        else -> assertSame("${stub.key}: the very object the interpreter returned must come back", expected, actual)
      }
      driven += stub.key
    }
    // Anti-vacuity: a compile that emitted nothing, or a `sample` that silently skipped a shape, must not
    // read as green. `sample` itself fails loudly on an unknown type, so this is the second net.
    assertTrue(
      "expected the corpus to drive at least $MIN_DRIVEN stubs, drove ${driven.size}: $driven",
      driven.size >= MIN_DRIVEN,
    )
  }

  // ── 2. The null guard, executed ───────────────────────────────────────────────────────────────────

  @Test fun `a non-null return still rejects a null, and a nullable one still accepts it`() {
    // The bytecode's own answer is not an acceptable oracle for whether the guard should be there: a change that
    // dropped `Intrinsics.checkNotNull` would flip both sides of the execution assertions below and stay green.
    // The oracle is the corpus source's declared nullability, frozen here.
    val shouldNullCheck = corpus.userStubs.filter { it.key !in NULLABLE_RETURNS }.map { it.key }.toSortedSet()
    assertEquals(
      "the emitted null guards no longer match the corpus's declared nullability. A non-null return that " +
        "stopped null-checking lets a null from an interpreted body escape into the app and NPE somewhere " +
        "unrelated — the same blank-screen-with-no-usable-stack failure the arity fix exists to remove.",
      shouldNullCheck.joinToString("\n"),
      corpus.userStubs.filter { it.nullChecksResult }.map { it.key }.toSortedSet().joinToString("\n"),
    )

    for (stub in corpus.userStubs) {
      val m = corpus.reflect(stub)
      corpus.plantHandler { null }
      val args = m.parameterTypes.map { corpus.sample(it) }.toTypedArray()
      val thrown = try {
        val r = m.invoke(corpus.receiverFor(m), *args)
        if (m.returnType != Void.TYPE) {
          assertNull("${stub.key}: a nullable return must pass a null through untouched", r)
        }
        null
      } catch (e: InvocationTargetException) {
        e.targetException
      }

      if (m.returnType == Void.TYPE) {
        // A Unit stub never coerces its result, so a null from the interpreter is simply discarded.
        assertNull("${stub.key}: a Unit stub must not throw on a null dispatch result", thrown)
        assertTrue("${stub.key}: a Unit stub must not null-check its result", !stub.nullChecksResult)
        continue
      }
      if (stub.nullChecksResult) {
        assertTrue(
          "${stub.key}: it emits Intrinsics.checkNotNull, so a null from an interpreted body must be " +
            "rejected AT the stub rather than escaping into the app to NPE somewhere unrelated — " +
            "instead it returned normally or threw $thrown",
          thrown is NullPointerException,
        )
      } else {
        assertNull(
          "${stub.key}: it emits no Intrinsics.checkNotNull, so a null must pass through, not throw $thrown",
          thrown,
        )
      }
    }
    // The two arms must both be populated, or a bug that collapsed every stub onto one of them would pass.
    val checked = corpus.userStubs.count { it.nullChecksResult }
    assertTrue("expected both null-checked and nullable stubs; checked=$checked of ${corpus.userStubs.size}", checked > 0)
    assertTrue("expected some nullable stubs; checked=$checked of ${corpus.userStubs.size}", checked < corpus.userStubs.size)
  }

  // ── 3. The rewritten set ──────────────────────────────────────────────────────────────────────────

  @Test fun `the corpus's rewritten set is exactly this`() {
    val actual = corpus.allStubs.map { it.key }.toSortedSet()
    val expected = REWRITTEN.toSortedSet()
    assertEquals(
      "the set of members the splitter rewrote changed.\n" +
        "  newly rewritten (over-admission, or a new shape to add a sample for): ${actual - expected}\n" +
        "  no longer rewritten (coverage evaporation — the round-trip tests go vacuous for these): " +
        "${expected - actual}",
      expected.joinToString("\n"),
      actual.joinToString("\n"),
    )
    // The refusal side, named rather than set-equal: these members exist in the output and must stay native.
    for (key in REFUSED) {
      assertTrue(
        "$key must exist in the corpus output, or the refusal assertion below proves nothing. " +
          "present=${corpus.allUserMethodKeys.filter { it.startsWith(key.substringBefore('#')) }}",
        key in corpus.allUserMethodKeys,
      )
      assertTrue("$key must NOT be rewritten to a dispatch stub", key !in actual)
    }
  }

  // ── 4. The arity probe, blanket ───────────────────────────────────────────────────────────────────

  @Test fun `no dispatch stub anywhere carries the function-arity probe`() {
    val probing = corpus.allStubs.filter { ARITY_PROBE in it.calls }.map { it.key }
    assertTrue(
      "TypeIntrinsics.beforeCheckcastToFunctionOfArity reports the LOWEST FunctionN a value implements, " +
        "so it rejects every ComposableLambdaImpl cast at an arity other than 2 — a value the CHECKCAST " +
        "on the next instruction would accept. No stub may emit it. These do: $probing",
      probing.isEmpty(),
    )
    // The blanket must actually reach the two sites the round-trip cannot execute: the value-class leaf
    // cast and the `super#` trampoline. If either stopped being a stub this assertion would go vacuous.
    assertTrue(
      "the value-class-wrapping-a-function-type leaf must be among the scanned stubs: ${corpus.allStubs.map { it.key }}",
      corpus.allStubs.any { it.key.startsWith("demo/Shapes#retSlot-") },
    )
    assertTrue(
      "the super-trampoline sibling must be among the scanned stubs",
      corpus.allStubs.any { it.key.startsWith("demo/Derived_INTERP#getSlot") },
    )
  }

  // ── 5. No orphan stubs ────────────────────────────────────────────────────────────────────────────

  @Test fun `every dispatch stub has a sibling of the same JVM signature`() {
    val orphans = corpus.userStubs.filter { stub ->
      val sibling = corpus.nodes["${stub.owner}$INTERP_SUFFIX"]
      sibling == null || sibling.methods.none { it.name == stub.name && it.desc == stub.desc }
    }
    assertTrue(
      "a rewritten member with no matching `_INTERP` member is an orphan stub: at runtime it dispatches " +
        "into a method table that has no such entry, which is the 'class not registered' blank screen. " +
        "Orphans: ${orphans.map { it.key }}",
      orphans.isEmpty(),
    )
  }

  private companion object {

    /** `androidx.compose.runtime.internal.ComposableLambdaImpl` implements `Function2` .. `Function21`. */
    const val COMPOSABLE_LAMBDA_MAX_ARITY = 21

    const val INTERP_SUFFIX = "_INTERP"

    const val ARITY_PROBE: String =
      "kotlin/jvm/internal/TypeIntrinsics.beforeCheckcastToFunctionOfArity(Ljava/lang/Object;I)Ljava/lang/Object;"

    const val DISPATCH: String = "com/skydoves/compose/hotswan/interpreter/runtime/Interpreter.dispatch"

    /**
     * The return-value null check a checked cast emits. Matched on the exact name: `checkNotNullParameter`
     * shares the prefix and guards an argument, which this corpus never supplies as null; treating the two as
     * one would misclassify every stub that happens to take a non-null reference parameter.
     */
    const val CHECK_NOT_NULL: String = "kotlin/jvm/internal/Intrinsics.checkNotNull("

    /** Floor for the value round-trip, so an empty or half-emitted compile cannot read as green. */
    const val MIN_DRIVEN = 50

    /**
     * Stubs whose return type alone does not determine a defect-exposing value. `retMulti2` is declared
     * `(Int, Int) -> Unit`; feeding it a `ComposableLambdaImpl` would prove nothing because that value's lowest
     * `FunctionN` is 2, so the probe would agree. It must be fed the corpus's `MultiImpl`, whose lowest is 1.
     */
    val MULTI_FUNCTION_RETURNS: Set<String> = setOf("demo/Shapes#retMulti2()Lkotlin/jvm/functions/Function2;")

    /**
     * Every member the splitter rewrites, as `owner#name+desc`, with `@JvmInline` name mangles normalised to
     * `-#` (the hash is a function of the Kotlin version's mangling scheme, not of hotswan behaviour).
     *
     * Set equality against this list is the point: an entry appearing means a refusal branch stopped refusing,
     * and an entry vanishing means a shape went native and the execution tests silently stopped covering it.
     */
    val REWRITTEN: List<String> = listOf(
      // top-level file facade: plain, extension receiver, vararg, defaulted, function-typed return
      "demo/CorpusKt#topLevel()Ljava/lang/String;",
      "demo/CorpusKt#ext(Ljava/lang/String;)Ljava/lang/String;",
      "demo/CorpusKt#varargs([I)I",
      "demo/CorpusKt#defaulted(I)I",
      "demo/CorpusKt#topLevelComposableFactory()Lkotlin/jvm/functions/Function4;",
      // data class: the GENERATED_DATA_CLASS_MEMBER origin allowance
      "demo/D#component1()I",
      "demo/D#copy(I)Ldemo/D;",
      "demo/D#toString()Ljava/lang/String;",
      "demo/D#hashCode()I",
      "demo/D#equals(Ljava/lang/Object;)Z",
      // open/override + the `super#` trampoline, at a plain and at a function-typed return
      "demo/Base#tag()Ljava/lang/String;",
      "demo/Base#getSlot()Lkotlin/jvm/functions/Function4;",
      "demo/Derived#tag()Ljava/lang/String;",
      "demo/Derived#getSlot()Lkotlin/jvm/functions/Function4;",
      "demo/Derived_INTERP#tag()Ljava/lang/String;",
      "demo/Derived_INTERP#getSlot()Lkotlin/jvm/functions/Function4;",
      // `object` members (instrumentObjects), incl. a @get:JvmName accessor and a function-typed getter
      "demo/Obj#getV()Ljava/lang/String;",
      "demo/Obj#getComposed()Lkotlin/jvm/functions/Function4;",
      "demo/Obj#renamedGetter()Ljava/lang/String;",
      "demo/Obj#f()I",
      // an `object` that implements a user subtype of a function type
      "demo/Impl#invoke(I)V",
      // the return-shape ladder
      "demo/Shapes#retUnit()V",
      "demo/Shapes#retString()Ljava/lang/String;",
      "demo/Shapes#retNullableString()Ljava/lang/String;",
      "demo/Shapes#retInt()I",
      "demo/Shapes#retNullableInt()Ljava/lang/Integer;",
      "demo/Shapes#retLong()J",
      "demo/Shapes#retDouble()D",
      "demo/Shapes#retFloat()F",
      "demo/Shapes#retBoolean()Z",
      "demo/Shapes#retChar()C",
      "demo/Shapes#retByte()B",
      "demo/Shapes#retShort()S",
      "demo/Shapes#retIntArray()[I",
      "demo/Shapes#retStringArray()[Ljava/lang/String;",
      "demo/Shapes#retBoxedArray()[Ljava/lang/Integer;",
      "demo/Shapes#retList()Ljava/util/List;",
      "demo/Shapes#retEnum()Ldemo/Mode;",
      "demo/Shapes#retHandler()Ldemo/Handler;",
      "demo/Shapes#retNullableNothing()Ljava/lang/Void;",
      "demo/Shapes#retNothing()Ljava/lang/Void;",
      // value classes: over a primitive, nested, over a reference, over a function type, and nullable
      "demo/Shapes#retDp-#()F",
      "demo/Shapes#retColor-#()J",
      "demo/Shapes#retTag-#()Ljava/lang/String;",
      "demo/Shapes#retSlot-#()Lkotlin/jvm/functions/Function3;",
      "demo/Shapes#retNullableDp-#()Ldemo/Dp;",
      // nullable over a reference: unboxed on the JVM directly and through nesting; boxed over a nullable one
      "demo/Shapes#retNullableTag-#()Ljava/lang/String;",
      "demo/Shapes#retNullableLabel-#()Ljava/lang/String;",
      "demo/Shapes#retNullableMaybeTag-#()Ldemo/MaybeTag;",
      // function types: plain, high arity, nullable, composable at 0/1/2 params, composable extension
      "demo/Shapes#retFn0()Lkotlin/jvm/functions/Function0;",
      "demo/Shapes#retFn1()Lkotlin/jvm/functions/Function1;",
      "demo/Shapes#retFn4()Lkotlin/jvm/functions/Function4;",
      "demo/Shapes#retFn10()Lkotlin/jvm/functions/Function10;",
      "demo/Shapes#retNullableFn4()Lkotlin/jvm/functions/Function4;",
      "demo/Shapes#retMulti2()Lkotlin/jvm/functions/Function2;",
      "demo/MultiImpl#invoke(I)V",
      "demo/MultiImpl#invoke(II)V",
      "demo/Shapes#retComposable0()Lkotlin/jvm/functions/Function2;",
      "demo/Shapes#retComposable1()Lkotlin/jvm/functions/Function3;",
      "demo/Shapes#retComposable2()Lkotlin/jvm/functions/Function4;",
      "demo/Shapes#retComposableExt()Lkotlin/jvm/functions/Function3;",
      // the two function-shaped types the arity probe must not be applied to
      "demo/Shapes#retSuspendFn()Lkotlin/jvm/functions/Function2;",
      "demo/Shapes#retFunctionMarker()Lkotlin/Function;",
      // a defined setter, and a @Composable member carrying Compose's synthetic parameters
      "demo/Shapes#setMutable(I)V",
      "demo/Shapes#Content(Ljava/lang/String;Landroidx/compose/runtime/Composer;I)V",
    )

    /**
     * Members that exist in the output and must stay native. Each pins one `shouldRewrite` /
     * `splittableFunctionsOf` / `shouldEmitSibling` refusal branch. Named rather than set-equal because the
     * non-stub side is dominated by compiler synthetics whose names carry unstable hashes.
     */
    val REFUSED: List<String> = listOf(
      "demo/Refused#inlined()Ljava/lang/String;", // inline
      "demo/Refused#suspended(Lkotlin/coroutines/Continuation;)Ljava/lang/Object;", // suspend
      "demo/Refused#generic(Ljava/lang/Object;)Ljava/lang/Object;", // type parameter
      "demo/Refused#parameterizedValueClass-#()Ljava/lang/Object;", // parameterized value class
      "demo/Refused#getDelegated()Ljava/lang/String;", // DELEGATED_PROPERTY_ACCESSOR
      "demo/Refused#getBacked()I", // DEFAULT_PROPERTY_ACCESSOR: refused by admitAccessor's DEFINED gate
      "demo/Shapes#getMutable()I", // ditto, beside a DEFINED setter on the same property
      "demo/D#getA()I", // ditto, on a data class
      "demo/Iface#defaultMethod()Ljava/lang/String;", // interface
      "demo/HasCompanion\$Companion#inCompanion()Ljava/lang/String;", // companion object
      "demo/HasNested\$Nested#inNested()Ljava/lang/String;", // nested class
      "demo/CorpusKt#defaulted\$default(IILjava/lang/Object;)I", // synthetic $default bridge
      "demo/D#copy\$default(Ldemo/D;IILjava/lang/Object;)Ldemo/D;", // ditto
      "demo/Impl#invoke(Ljava/lang/Object;)Ljava/lang/Object;", // bridge method
      "demo/MultiImpl#invoke(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", // 2-arg bridge
      "demo/Shapes#<init>()V", // constructor
    )

    /**
     * The stubs whose result must not be null-checked, read off the corpus source: every `Unit`-returning member
     * (nothing to coerce) plus every member declared with a `?` return. The complement must be null-checked.
     * This is the independent oracle the emitted bytecode is diffed against.
     */
    val NULLABLE_RETURNS: Set<String> = setOf(
      "demo/Impl#invoke(I)V",
      "demo/MultiImpl#invoke(I)V",
      "demo/MultiImpl#invoke(II)V",
      "demo/Shapes#retUnit()V",
      "demo/Shapes#setMutable(I)V",
      "demo/Shapes#Content(Ljava/lang/String;Landroidx/compose/runtime/Composer;I)V",
      "demo/Shapes#retNullableString()Ljava/lang/String;",
      "demo/Shapes#retNullableInt()Ljava/lang/Integer;",
      "demo/Shapes#retNullableDp-#()Ldemo/Dp;",
      "demo/Shapes#retNullableTag-#()Ljava/lang/String;",
      "demo/Shapes#retNullableLabel-#()Ljava/lang/String;",
      "demo/Shapes#retNullableMaybeTag-#()Ldemo/MaybeTag;",
      "demo/Shapes#retNullableFn4()Lkotlin/jvm/functions/Function4;",
      "demo/Shapes#retNullableNothing()Ljava/lang/Void;",
    )

    /** One compile for the whole class. Every test reads this. */
    val corpus: Corpus by lazy { Corpus.compile() }

    val INTERPRETER_STUB: String = """
      package com.skydoves.compose.hotswan.interpreter.runtime

      object Interpreter {
        @JvmField var handler: ((String, String, Array<Any?>) -> Any?)? = null
        fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? =
          handler?.invoke(internalName, nameAndDesc, args)
      }
    """

    /**
     * One declaration per handled shape. Every member here is a shape real apps contain: the function-typed
     * `object` getter is an `errorFallback`-style composable slot reduced to its mechanism, the nested value
     * class is Compose's `Color` (wraps `ULong` wraps `Long`), and the data-class members are the
     * `GENERATED_DATA_CLASS_MEMBER` allowance every `data class` exercises.
     */
    val CORPUS_SRC: String = """
      package demo

      import androidx.compose.runtime.Composable

      @JvmInline value class Dp(val value: Float)
      @JvmInline value class Ulong(val raw: Long)
      @JvmInline value class Color(val raw: Ulong)
      @JvmInline value class Tag(val raw: String)
      @JvmInline value class Slot(val content: @Composable (Int) -> Unit)
      @JvmInline value class Label(val tag: Tag)
      @JvmInline value class MaybeTag(val raw: String?)

      interface Handler : (Int) -> Unit
      enum class Mode { A, B }

      // A value implementing MORE THAN ONE FunctionN, in plain Kotlin with no Compose involved. Its lowest
      // is Function1, so the arity probe answers 1 for it and rejects it at a declared arity of 2 — the
      // blank-screen mechanism with none of Compose's ingredients. The carve-out is keyed on this, not on
      // `@Composable`, and this is what proves the difference.
      interface Multi : (Int) -> Unit, (Int, Int) -> Unit
      class MultiImpl : Multi {
        override fun invoke(p1: Int) {}
        override fun invoke(p1: Int, p2: Int) {}
      }

      class Shapes {
        fun retUnit() {}
        fun retString(): String = "s"
        fun retNullableString(): String? = null
        fun retInt(): Int = 1
        fun retNullableInt(): Int? = 1
        fun retLong(): Long = 1L
        fun retDouble(): Double = 1.0
        fun retFloat(): Float = 1f
        fun retBoolean(): Boolean = true
        fun retChar(): Char = 'a'
        fun retByte(): Byte = 1
        fun retShort(): Short = 1
        fun retIntArray(): IntArray = IntArray(0)
        fun retStringArray(): Array<String> = emptyArray()
        fun retBoxedArray(): Array<Int> = emptyArray()
        fun retList(): List<String> = emptyList()
        fun retEnum(): Mode = Mode.A
        fun retDp(): Dp = Dp(1f)
        fun retColor(): Color = Color(Ulong(1L))
        fun retTag(): Tag = Tag("t")
        fun retSlot(): Slot = Slot({ _ -> })
        fun retNullableDp(): Dp? = null
        fun retNullableTag(): Tag? = null
        fun retNullableLabel(): Label? = null
        fun retNullableMaybeTag(): MaybeTag? = null
        fun retHandler(): Handler = Impl
        fun retFn0(): () -> Unit = {}
        fun retFn1(): (Int) -> Unit = {}
        fun retFn4(): (Int, Int, Int, Int) -> Unit = { _, _, _, _ -> }
        fun retFn10(): (Int, Int, Int, Int, Int, Int, Int, Int, Int, Int) -> Unit =
          { _, _, _, _, _, _, _, _, _, _ -> }
        fun retNullableFn4(): ((Int, Int, Int, Int) -> Unit)? = null
        fun retMulti2(): (Int, Int) -> Unit = MultiImpl()
        fun retComposable0(): @Composable () -> Unit = {}
        fun retComposable1(): @Composable (Int) -> Unit = {}
        fun retComposable2(): @Composable (Int, Int) -> Unit = { _, _ -> }
        fun retComposableExt(): @Composable Shapes.() -> Unit = {}
        fun retSuspendFn(): suspend (Int) -> Unit = { }
        fun retFunctionMarker(): Function<Unit> = {}
        fun retNullableNothing(): Nothing? = null
        fun retNothing(): Nothing = throw IllegalStateException("x")

        var mutable: Int = 0
          set(v) { field = v + 1 }

        @Composable fun Content(name: String) { }
      }

      object Impl : Handler { override fun invoke(p1: Int) {} }

      class Refused {
        inline fun inlined(): String = "i"
        suspend fun suspended(): String = "s"
        fun <T> generic(v: T): T = v
        fun parameterizedValueClass(): Result<Unit> = Result.success(Unit)
        val delegated: String by lazy { "d" }
        val backed: Int = 3
      }

      interface Iface { fun defaultMethod(): String = "i" }

      class HasCompanion { companion object { fun inCompanion(): String = "c" } }

      class HasNested { class Nested { fun inNested(): String = "n" } }

      object Obj {
        val v: String get() = "o"
        val composed: @Composable (Int, Int) -> Unit get() = { _, _ -> }
        @get:JvmName("renamedGetter") val renamed: String get() = "r"
        fun f(): Int = 1
      }

      data class D(val a: Int)

      open class Base {
        open fun tag(): String = "base"
        open val slot: @Composable (Int, Int) -> Unit get() = { _, _ -> }
      }

      class Derived : Base() {
        override fun tag(): String = "d" + super.tag()
        override val slot: @Composable (Int, Int) -> Unit get() = super.slot
      }

      fun topLevel(): String = "t"
      fun String.ext(): String = this
      fun varargs(vararg xs: Int): Int = xs.size
      fun defaulted(a: Int = 1): Int = a
      fun topLevelComposableFactory(): @Composable (Int, Int) -> Unit = { _, _ -> }
    """

    /** Strip a `@JvmInline` name mangle so the rewritten-set check does not pin the Kotlin version's hashing scheme. */
    fun normalizeMangle(name: String): String =
      if ('-' in name) name.substringBeforeLast('-') + "-#" else name
  }

  /** One emitted method that carries a dispatch stub body. */
  internal class Stub(val owner: String, val node: MethodNode, val calls: List<String>) {
    val name: String get() = node.name
    val desc: String get() = node.desc

    /** `owner#name+desc`, with any value-class mangle normalised. */
    val key: String = "$owner#${normalizeMangle(node.name)}${node.desc}"

    /** Does the emitted body null-check the dispatch result (as opposed to an argument)? */
    val nullChecksResult: Boolean = calls.any { it.startsWith(CHECK_NOT_NULL) }
  }

  /** The one compile, plus everything the tests read off it. */
  internal class Corpus(val result: RealComposeK2Compiler.Result) {

    val loader: ClassLoader = RealComposeK2Compiler.classLoaderFor(result)

    val nodes: Map<String, ClassNode> = result.emittedClassInternalNames().associateWith { internal ->
      ClassNode().also { ClassReader(result.bytesOf(internal)!!).accept(it, ClassReader.SKIP_FRAMES) }
    }

    val allStubs: List<Stub> = nodes.flatMap { (internal, node) ->
      node.methods.mapNotNull { m ->
        val calls = m.instructions.toArray().filterIsInstance<MethodInsnNode>()
          .map { "${it.owner}.${it.name}${it.desc}" }
        if (calls.any { it.startsWith(DISPATCH) }) Stub(internal, m, calls) else null
      }
    }

    /** Stubs on user classes: the ones a test can construct and invoke. Excludes the `_INTERP` siblings. */
    val userStubs: List<Stub> = allStubs.filterNot { INTERP_SUFFIX in it.owner }

    val allUserMethodKeys: Set<String> = nodes
      .filterKeys { it.startsWith("demo/") && INTERP_SUFFIX !in it }
      .flatMap { (internal, node) -> node.methods.map { "$internal#${normalizeMangle(it.name)}${it.desc}" } }
      .toSet()

    private val interpreterClass: Class<*> =
      loader.loadClass("com.skydoves.compose.hotswan.interpreter.runtime.Interpreter")

    private val instances = mutableMapOf<Class<*>, Any>()

    /** Make [Interpreter.dispatch] answer with whatever [value] yields: the stand-in interpreted body. */
    fun plantHandler(value: () -> Any?) {
      interpreterClass.getField("handler").set(
        interpreterClass.getField("INSTANCE").get(null),
        { _: String, _: String, _: Array<Any?> -> value() },
      )
    }

    fun reflect(stub: Stub): Method {
      val cls = loader.loadClass(stub.owner.replace('/', '.'))
      return cls.declaredMethods.singleOrNull { it.name == stub.name && Type.getMethodDescriptor(it) == stub.desc }
        ?: throw AssertionError("no single reflective match for ${stub.key} in ${cls.declaredMethods.toList()}")
    }

    fun receiverFor(m: Method): Any? = if (Modifier.isStatic(m.modifiers)) null else instanceOf(m.declaringClass)

    /**
     * The value the stand-in interpreter returns from [stub]. Normally [sample] of the JVM return type;
     * [MULTI_FUNCTION_RETURNS] names the stubs that need a value [sample] cannot pick from the type alone.
     */
    fun sampleFor(stub: Stub, type: Class<*>): Any? =
      if (stub.key in MULTI_FUNCTION_RETURNS) instanceOf(loader.loadClass("demo.MultiImpl")) else sample(type)

    /**
     * A canonical value of [type] for the stand-in interpreter to return (and for arguments). Deliberately
     * total-or-loud: an unhandled type throws rather than yielding null, so a newly added corpus shape can never
     * be driven with a value that makes its assertion vacuous.
     *
     * A `kotlin.FunctionN` in `2..21` is answered with a real `ComposableLambdaImpl`. That is the point: it
     * implements `Function2` through `Function21`, so `TypeIntrinsics.getFunctionArity` reports 2 for it at every
     * one of them, and any stub whose cast consults the arity fails exactly as it would on a device. Outside that
     * window it genuinely is not a `FunctionN`, so a `CHECKCAST` would rightly reject it and the assertion would
     * be testing the wrong thing; those get a single-interface proxy, whose arity the probe reads correctly. Arity
     * 0/1 therefore cannot exhibit the defect through Compose's own type; `MULTI_FUNCTION_RETURNS` covers the
     * mechanism with plain Kotlin instead.
     */
    fun sample(type: Class<*>): Any? = when {
      type == Void.TYPE -> Unit
      type == java.lang.Void::class.java -> null
      type == Int::class.javaPrimitiveType || type == Integer::class.java -> 4242
      type == Long::class.javaPrimitiveType || type == java.lang.Long::class.java -> 4242L
      type == Double::class.javaPrimitiveType || type == java.lang.Double::class.java -> 42.5
      type == Float::class.javaPrimitiveType || type == java.lang.Float::class.java -> 42.5f
      type == Boolean::class.javaPrimitiveType || type == java.lang.Boolean::class.java -> true
      type == Char::class.javaPrimitiveType || type == Character::class.java -> 'z'
      type == Byte::class.javaPrimitiveType || type == java.lang.Byte::class.java -> 42.toByte()
      type == Short::class.javaPrimitiveType || type == java.lang.Short::class.java -> 4242.toShort()
      type == String::class.java -> String(charArrayOf('h', 'o', 't', 's', 'w', 'a', 'n'))
      type == Any::class.java -> Any()
      type.isArray -> java.lang.reflect.Array.newInstance(type.componentType, 1)
      type.isEnum -> type.enumConstants.first()
      isFunctionType(type) -> {
        val arity = type.name.removePrefix("kotlin.jvm.functions.Function").toIntOrNull()
        if (arity == null || arity in 2..COMPOSABLE_LAMBDA_MAX_ARITY) {
          composableLambda
        } else {
          Proxy.newProxyInstance(loader, arrayOf(type)) { _, _, _ -> null }
        }
      }
      // A `@JvmInline value class` in a boxed position: build one through its own `box-impl`, which is how an
      // interpreted body's return crosses the boundary.
      type.declaredMethods.any { it.name == "box-impl" } -> {
        val box = type.declaredMethods.single { it.name == "box-impl" }
        box.invoke(null, sample(box.parameterTypes.single()))
      }
      type.isInterface -> Proxy.newProxyInstance(loader, arrayOf(type)) { _, _, _ -> null }
      else -> instanceOf(type)
    }

    /**
     * `kotlin.FunctionN` and the arity-less `kotlin.Function` marker, plus any user subtype of one (the
     * corpus's `demo.Handler`). All three are legitimate return types of a rewritten member, and the
     * `ComposableLambdaImpl` satisfies the first two directly.
     */
    private fun isFunctionType(type: Class<*>): Boolean =
      type.name.startsWith("kotlin.jvm.functions.Function") || type.name == "kotlin.Function"

    /** A real `ComposableLambdaImpl`, loaded through [loader] so its supertypes are the ones the stubs see. */
    val composableLambda: Any by lazy {
      loader.loadClass("androidx.compose.runtime.internal.ComposableLambdaImpl")
        .getConstructor(Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Any::class.java)
        .newInstance(1, false, null)
    }

    /** A cached instance of [cls]: its `INSTANCE` singleton if it is an `object`, else its cheapest ctor. */
    private fun instanceOf(cls: Class<*>): Any = instances.getOrPut(cls) {
      cls.declaredFields.firstOrNull { it.name == "INSTANCE" && Modifier.isStatic(it.modifiers) }
        ?.let { return@getOrPut it.get(null) }
      val ctor = cls.declaredConstructors.minByOrNull { it.parameterCount }
        ?: throw AssertionError("no constructor to build a receiver of ${cls.name}")
      ctor.isAccessible = true
      ctor.newInstance(*ctor.parameterTypes.map { sample(it) }.toTypedArray())
    }

    companion object {
      fun compile(): Corpus {
        val work = File(
          System.getProperty("java.io.tmpdir"),
          "hotswan-shape-corpus-${ProcessHandle.current().pid()}-${System.nanoTime()}",
        ).apply { mkdirs() }
        Runtime.getRuntime().addShutdownHook(Thread { work.deleteRecursively() })
        val r = RealComposeK2Compiler.compile(
          workDir = work,
          moduleName = "shapecorpus",
          sources = mapOf("Interpreter.kt" to INTERPRETER_STUB, "Corpus.kt" to CORPUS_SRC),
          hotswanPluginOptions = listOf(
            "dispatchRewriteEnabled=true",
            "instrumentObjects=true",
            // The stand-in `Interpreter` is itself an `object`; instrumenting it would rewrite `dispatch` into a
            // call to `dispatch`. Production never faces this: the real facade ships pre-compiled.
            "excludePatterns=com.skydoves.compose.hotswan.interpreter.runtime.**",
          ),
        )
        if (!r.exitOk) fail("the shape corpus must compile: ${r.errors}")
        return Corpus(r)
      }
    }
  }
}
