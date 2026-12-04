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

import com.skydoves.compose.hotswan.interpreter.runtime.testutil.StubArtBridge
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.VarInsnNode

// ─── Fixtures: compiled by the real Kotlin compiler, so InlineClassLowering is ground truth ───
//
// Kotlin folds a function's return type into its `-<hash>` mangle suffix only for a class member
// (`LanguageFeature.MangleClassMembersReturningInlineClasses`); a top-level function hashes its
// parameters alone. `ClassSplitter` copies a file's top-level functions into the `_INTERP` sibling
// class, which is exactly that promotion.
//
// So the fixture is one set of signatures declared twice: at file level (the user class) and inside
// an object (the sibling). Kotlin, not this test, decides the hashes; the test asserts the relation.

/** Single-field value class over a 2-slot primitive: the `androidx.compose.ui.graphics.Color` shape. */
@JvmInline
value class HsSeed(val value: Long)

/** Value-class param and value-class return. */
private fun hsAnchorFor(seed: HsSeed): HsSeed = HsSeed(seed.value + 1L)

/** Same, public, to show visibility is not what moves the hash. */
public fun hsAnchorForPublic(seed: HsSeed): HsSeed = HsSeed(seed.value + 1L)

/** Value-class param, ordinary return. */
private fun hsPaletteFor(seed: HsSeed): String = seed.value.toString()

/** No value-class param, value-class return. */
private fun hsCacheFor(dayOnly: Boolean): HsSeed = HsSeed(if (dayOnly) 1L else 0L)

/**
 * The same signatures as class members: what `ClassSplitter` turns the top-level declarations above
 * into when it copies them onto `<File>Kt_INTERP`.
 */
public object HsSiblingShape {
  private fun hsAnchorFor(seed: HsSeed): HsSeed = HsSeed(seed.value + 1L)
  public fun hsAnchorForPublic(seed: HsSeed): HsSeed = HsSeed(seed.value + 1L)
  public fun hsPaletteFor(seed: HsSeed): String = seed.value.toString()
  public fun hsCacheFor(dayOnly: Boolean): HsSeed = HsSeed(if (dayOnly) 1L else 0L)

  /** Keeps the `private` member used, so the fixture carries no "never used" warning. */
  public fun probe(): Long = hsAnchorFor(HsSeed(0L)).value
}

/**
 * A call site spelling a value-class-returning function's top-level mangle must resolve the
 * `_INTERP` sibling's body, which carries a different mangle for the same method:
 *
 * ```
 * user class : private static long anchorFor-8_81llA(long)   ← every call site + access$…
 * sibling    : public  static long anchorFor-l2rxGTc(long)   ← the only body the app has
 * ```
 *
 * Without the repair, a structural reload that adds such a function is inert: the call goes to ART
 * and fails with `NoSuchMethodError`. See [InterpretedClass.findMangleSuffixToleratedMethod].
 */
class ValueClassReturnMangleResolutionTest {

  @After
  fun restoreKillSwitch() {
    InterpretedClass.mangleToleranceEnabled = true
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // 1. The premise, checked against the real compiler rather than assumed.
  // ─────────────────────────────────────────────────────────────────────────────

  /**
   * The discriminator, isolated. Not "the name is mangled" (both spellings are), and not visibility
   * (see [visibility_does_not_move_the_hash]): `ClassSplitter` turns a top-level function into a
   * class member, and Kotlin hashes a class member's return type into the suffix while a top-level
   * function's suffix comes from its parameters alone. A function with an ordinary return type keeps
   * its hash, as asserted below.
   */
  @Test
  fun promoting_a_top_level_fn_to_a_class_member_moves_the_hash_iff_the_return_is_a_value_class() {
    // value-class param + value-class return.
    assertNotEquals(
      "the top-level original and its sibling-class copy must hash differently — that difference " +
        "IS the defect (${topLevel("hsAnchorFor")} vs ${member("hsAnchorFor")})",
      suffixOf(topLevel("hsAnchorFor")),
      suffixOf(member("hsAnchorFor")),
    )

    // value-class param + ordinary return: resolves without any repair.
    assertEquals(
      "an ordinary return type must leave the hash alone (${topLevel("hsPaletteFor")} vs " +
        "${member("hsPaletteFor")})",
      suffixOf(topLevel("hsPaletteFor")),
      suffixOf(member("hsPaletteFor")),
    )
  }

  /**
   * No value-class parameter at all, so the top-level original is not mangled while the sibling copy
   * is. This is the same split in the direction [InterpretedClass.findValueClassToleratedMethod]
   * handles.
   */
  @Test
  fun a_value_class_return_alone_mangles_the_sibling_copy_and_not_the_original() {
    assertFalse("top-level original is unmangled: ${topLevel("hsCacheFor")}", '-' in topLevel("hsCacheFor"))
    assertTrue("sibling copy is mangled: ${member("hsCacheFor")}", '-' in member("hsCacheFor"))
  }

  /** Visibility does not explain the split; pinned so it is not re-derived. */
  @Test
  fun visibility_does_not_move_the_hash() {
    assertEquals(suffixOf(topLevel("hsAnchorFor")), suffixOf(topLevel("hsAnchorForPublic")))
    assertEquals(suffixOf(member("hsAnchorFor")), suffixOf(member("hsAnchorForPublic")))
  }

  /** The descriptor is identical across the split, which is what makes the repair safe. */
  @Test
  fun the_split_changes_only_the_name_never_the_descriptor() {
    assertEquals("(J)J", descriptorOfTopLevel("hsAnchorFor"))
    assertEquals("(J)J", descriptorOfMember("hsAnchorFor"))
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // 2. The lookup, with the real spellings the compiler just produced.
  // ─────────────────────────────────────────────────────────────────────────────

  /** The core case, at the seam that owns it. */
  @Test
  fun a_call_site_spelling_the_original_mangle_resolves_the_sibling_body() {
    val ic = classWith(member("hsAnchorFor") to "(J)J")
    val found = ic.findDeclaredMethod(topLevel("hsAnchorFor") + "(J)J")
    assertNotNull(
      "the only body this class HAS is the sibling's; refusing it routes a brand-new " +
        "function to ART and makes the whole reload inert",
      found,
    )
    assertEquals(member("hsAnchorFor"), found!!.name)
  }

  /** …and the other way round, for a caller that spells the sibling's name. */
  @Test
  fun a_call_site_spelling_the_sibling_mangle_resolves_the_original_body() {
    val ic = classWith(topLevel("hsAnchorFor") to "(J)J")
    assertEquals(topLevel("hsAnchorFor"), ic.findDeclaredMethod(member("hsAnchorFor") + "(J)J")?.name)
  }

  /**
   * An unmangled call site against a mangled sibling body, the direction
   * [InterpretedClass.findValueClassToleratedMethod] repairs. Pinned here because the mangle
   * tolerance shares the `contains('-')` bail-out that guards it.
   */
  @Test
  fun an_unmangled_call_site_still_resolves_a_mangled_sibling_body() {
    val ic = classWith(member("hsCacheFor") to "(Z)J")
    assertEquals(member("hsCacheFor"), ic.findDeclaredMethod(topLevel("hsCacheFor") + "(Z)J")?.name)
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // 3. What the repair must refuse. Each of these is a way to run the wrong body.
  // ─────────────────────────────────────────────────────────────────────────────

  /** An exact key always wins; the fallbacks may not shadow a genuinely-declared method. */
  @Test
  fun an_exact_match_is_never_overridden_by_the_fallback() {
    val ic = classWith("f-AAAAAAA" to "(J)J", "f-BBBBBBB" to "(J)J")
    assertEquals("f-AAAAAAA", ic.findDeclaredMethod("f-AAAAAAA(J)J")?.name)
    assertEquals("f-BBBBBBB", ic.findDeclaredMethod("f-BBBBBBB(J)J")?.name)
  }

  /**
   * `fun f(c: Color)` and `fun f(u: ULong)` both erase to `f-<hash>(J)V`: the mangle is the only
   * thing that tells them apart, so with the mangle unusable there is no honest answer. Refuse, so
   * the worst case of this fallback is the same as having no fallback.
   */
  @Test
  fun two_candidates_sharing_base_name_and_descriptor_are_refused_not_guessed() {
    val ic = classWith("f-AAAAAAA" to "(J)J", "f-BBBBBBB" to "(J)J")
    assertNull(ic.findDeclaredMethod("f-CCCCCCC(J)J"))
  }

  /** The descriptor must be byte-identical; mangling never changes it. */
  @Test
  fun a_differing_descriptor_is_not_matched() {
    val ic = classWith("f-AAAAAAA" to "(J)I")
    assertNull(ic.findDeclaredMethod("f-BBBBBBB(J)J"))
    assertNull(ic.findDeclaredMethod("f-BBBBBBB(I)I"))
  }

  /**
   * `box-impl` / `unbox-impl` / `equals-impl0` / `constructor-impl` are real, distinct members of a
   * value class, not hashes. Matching one against a hashed sibling would silently run the wrong
   * body, so only Kotlin's exact suffix shape (7 base64url chars) counts as a mangle.
   */
  @Test
  fun the_impl_suffix_family_is_never_treated_as_a_mangle() {
    val ic = classWith("box-impl" to "(J)J")
    assertNull(ic.findDeclaredMethod("box-AAAAAAA(J)J"))
    assertEquals("box-impl", InterpretedClass.mangleBaseOf("box-impl"))
    assertEquals("equals-impl0", InterpretedClass.mangleBaseOf("equals-impl0"))
    assertEquals("constructor-impl", InterpretedClass.mangleBaseOf("constructor-impl"))
  }

  /** Every real suffix this fixture produced is the 7-char shape [InterpretedClass.mangleBaseOf] keys on. */
  @Test
  fun the_recognised_suffix_shape_matches_what_kotlin_emits() {
    for (name in listOf(topLevel("hsAnchorFor"), member("hsAnchorFor"), member("hsCacheFor"))) {
      assertEquals("$name base", name.substringBefore('-'), InterpretedClass.mangleBaseOf(name))
      assertEquals("$name suffix length", 7, suffixOf(name).length)
    }
  }

  /** A base64url hash may itself contain `-`, so the separator is the first dash, not the last. */
  @Test
  fun a_hash_containing_a_dash_is_still_one_suffix() {
    assertEquals("f", InterpretedClass.mangleBaseOf("f-a-bcdef"))
    assertEquals("f", InterpretedClass.mangleBaseOf("f-8_81llA"))
    assertEquals("plain", InterpretedClass.mangleBaseOf("plain"))
    assertEquals("f-toolongsuffix", InterpretedClass.mangleBaseOf("f-toolongsuffix"))
    assertEquals("access\$f", InterpretedClass.mangleBaseOf("access\$f"))
    // 7 chars, but not the base64url alphabet: a `$` can only come from a synthetic name.
    assertEquals("f-ab\$defg", InterpretedClass.mangleBaseOf("f-ab\$defg"))
  }

  /** Constructors are never mangled and must never be re-pointed. */
  @Test
  fun constructors_are_left_alone() {
    val ic = classWith("<init>" to "(J)V")
    assertNull(ic.findDeclaredMethod("<init>-AAAAAAA(J)V"))
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // 4. The alias memo must never outlive the table it was derived from.
  // ─────────────────────────────────────────────────────────────────────────────

  /**
   * A reload that lands the exact spelling must win over a repair cached from the previous table.
   * Without the [InterpretedClass.replaceMethodTable] drop, the class would keep serving the
   * pre-reload body under the repaired name.
   */
  @Test
  fun a_swap_drops_a_cached_alias() {
    val ic = classWith(member("hsAnchorFor") to "(J)J")
    val want = topLevel("hsAnchorFor") + "(J)J"
    assertEquals(member("hsAnchorFor"), ic.findDeclaredMethod(want)?.name)

    val exact = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, topLevel("hsAnchorFor"), "(J)J", null, null)
    ic.replaceMethodTable(java.util.concurrent.ConcurrentHashMap(mapOf(want to exact)))
    assertSame("the swapped-in exact body must win over the cached alias", exact, ic.findDeclaredMethod(want))
  }

  /** A cached negative must not survive a swap that adds the method either. */
  @Test
  fun a_swap_drops_a_cached_miss() {
    val ic = classWith("unrelated" to "(J)J")
    val want = "f-AAAAAAA(J)J"
    assertNull(ic.findDeclaredMethod(want))
    assertNull(ic.findDeclaredMethod(want)) // second call is served from the negative memo

    val added = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "f-BBBBBBB", "(J)J", null, null)
    ic.replaceMethodTable(java.util.concurrent.ConcurrentHashMap(mapOf("f-BBBBBBB(J)J" to added)))
    assertSame(added, ic.findDeclaredMethod(want))
  }

  /** Memoising may not change the answer: repeat lookups are identical. */
  @Test
  fun the_memo_is_answer_preserving() {
    val ic = classWith(member("hsAnchorFor") to "(J)J")
    val want = topLevel("hsAnchorFor") + "(J)J"
    assertSame(ic.findDeclaredMethod(want), ic.findDeclaredMethod(want))
    assertSame(ic.methodTable[member("hsAnchorFor") + "(J)J"], ic.findDeclaredMethod(want))
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // 5. Through the interpreter, and the kill switch.
  // ─────────────────────────────────────────────────────────────────────────────

  /**
   * End to end: an interpreted `INVOKESTATIC` naming the original spelling of a method that exists
   * only under the sibling spelling must run the interpreted body instead of reaching ART, where
   * `StackInterpreter.invokeArtOrIgnoreUnknown` would throw `NoSuchMethodError`.
   */
  @Test
  fun the_interpreter_runs_the_sibling_body_instead_of_reaching_for_ART() {
    assertEquals(43L, runCallerThroughInterpreter())
  }

  /** `setprop debug.hotswan.mangleTolerance false` disables the repair and routes the call to ART. */
  @Test
  fun the_kill_switch_restores_ART_routing() {
    InterpretedClass.mangleToleranceEnabled = false
    val ic = classWith(member("hsAnchorFor") to "(J)J")
    assertNull(ic.findDeclaredMethod(topLevel("hsAnchorFor") + "(J)J"))
    try {
      runCallerThroughInterpreter()
      fail("expected the ART hand-off")
    } catch (expected: NoSuchMethodError) {
      assertTrue(expected.message.orEmpty().contains(topLevel("hsAnchorFor")))
    }
  }

  // ─────────────────────────────────────────────────────────────────────────────

  /**
   * `caller()J` does `LDC 42L; INVOKESTATIC <owner>.<top-level spelling>(J)J; LRETURN`, while the
   * class declares only `<sibling spelling>(J)J` = `arg + 1`. 43 ⇒ the interpreted body ran.
   */
  private fun runCallerThroughInterpreter(): Any? {
    val owner = "com/skydoves/compose/hotswan/interpreter/runtime/MangleSplitOwner"

    val sibling = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
      member("hsAnchorFor"),
      "(J)J",
      null,
      null,
    )
    sibling.instructions = InsnList().apply {
      add(VarInsnNode(Opcodes.LLOAD, 0))
      add(LdcInsnNode(1L))
      add(InsnNode(Opcodes.LADD))
      add(InsnNode(Opcodes.LRETURN))
    }
    sibling.tryCatchBlocks = mutableListOf()
    sibling.maxStack = 4
    sibling.maxLocals = 2

    val caller = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "caller", "()J", null, null)
    caller.instructions = InsnList().apply {
      add(LdcInsnNode(42L))
      add(MethodInsnNode(Opcodes.INVOKESTATIC, owner, topLevel("hsAnchorFor"), "(J)J", false))
      add(InsnNode(Opcodes.LRETURN))
    }
    caller.tryCatchBlocks = mutableListOf()
    caller.maxStack = 4
    caller.maxLocals = 0

    val node = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = owner
      superName = "java/lang/Object"
      methods.add(sibling)
      methods.add(caller)
    }
    val ic = InterpretedClass(node)
    val table = ClassTable()
    table.installNew(ic)
    // The bridge answers exactly as `ReflectionArtBridge` does for a method the DEX does not have.
    val bridge = object : StubArtBridge() {
      override fun invoke(
        opcode: Int,
        ownerInternalName: String,
        name: String,
        descriptor: String,
        receiver: Any?,
        args: Array<Any?>,
      ): Any? = throw NoSuchMethodError("method $ownerInternalName.$name$descriptor not found")

      override fun loadArtClass(internalName: String): Class<*> = throw ClassNotFoundException(internalName)
    }
    return StackInterpreter(table, bridge).interpret(ic, caller, emptyArray())
  }

  private fun classWith(vararg methods: Pair<String, String>): InterpretedClass {
    val node = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = "com/skydoves/compose/hotswan/interpreter/runtime/MangleSplitFixture"
      superName = "java/lang/Object"
    }
    for ((name, desc) in methods) {
      val m = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, name, desc, null, null)
      m.instructions = InsnList()
      m.tryCatchBlocks = mutableListOf()
      node.methods.add(m)
    }
    val ic = InterpretedClass(node)
    for ((name, desc) in methods) {
      assertSame(
        "fixture self-check: $name$desc must be exactly resolvable",
        ic.methodTable[name + desc],
        ic.findDeclaredMethod(name + desc),
      )
    }
    return ic
  }

  private companion object {
    /** The file facade the top-level fixtures compiled into: the user class. */
    private val USER_CLASS: Class<*> =
      Class.forName("com.skydoves.compose.hotswan.interpreter.runtime.ValueClassReturnMangleResolutionTestKt")

    /** The object the same signatures compiled into as class members: the `_INTERP` sibling. */
    private val SIBLING_CLASS: Class<*> = HsSiblingShape::class.java

    /** The JVM name Kotlin emitted for the top-level fixture whose source name is [sourceName]. */
    fun topLevel(sourceName: String): String = jvmNameIn(USER_CLASS, sourceName)

    /** The JVM name Kotlin emitted for the class-member fixture whose source name is [sourceName]. */
    fun member(sourceName: String): String = jvmNameIn(SIBLING_CLASS, sourceName)

    fun descriptorOfTopLevel(sourceName: String): String = descriptorIn(USER_CLASS, sourceName)

    fun descriptorOfMember(sourceName: String): String = descriptorIn(SIBLING_CLASS, sourceName)

    private fun jvmNameIn(owner: Class<*>, sourceName: String): String =
      owner.declaredMethods.map { it.name }.single { it == sourceName || it.startsWith("$sourceName-") }

    private fun descriptorIn(owner: Class<*>, sourceName: String): String =
      Type.getMethodDescriptor(
        owner.declaredMethods.single { it.name == sourceName || it.name.startsWith("$sourceName-") },
      )

    fun suffixOf(jvmName: String): String = jvmName.substringAfter('-', "")
  }
}
