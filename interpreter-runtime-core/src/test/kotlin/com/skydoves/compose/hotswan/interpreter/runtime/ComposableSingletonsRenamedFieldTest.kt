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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.FieldNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.MethodNode

// Compose hoists every capture-free `@Composable` lambda into a per-file
// `ComposableSingletons$<File>Kt` and names the field `"lambda$" + <durable key>`, where the
// durable key is built from the lambda's *enclosing-declaration path*. Any edit that re-parents
// the lambda moves that path (wrapping its call in a container or an `if`, extracting it into a
// new function, renaming the enclosing composable), for example:
//
//   ComposableSingletons$HomeKt.lambda$-1878788567  ->  lambda$632521759
//
// ART can neither add nor rename a static field at reload time, so the reloaded class reads a
// field ART does not have.
//
// The read lands in `StackInterpreter.getStatic`'s baseline-static ART-identity branch, which
// establishes that the owning class is on ART but must not assume the field is. `staticInitReloaded` is
// false here: the flag rides the compose-noise-tolerant `<clinit>` fingerprint, which deliberately
// normalises `lambda$<key>` field names (ClassTable `composeNoiseTolerantFingerprint`, pinned by
// `FingerprintDenoiseTest`) so that a pure group-key shift is not mistaken for a clinit change; a
// rename therefore looks like "nothing changed". Meanwhile the interpreted `<clinit>` did re-run
// (it rides the exact body fingerprint) and stored the correct `ComposableLambda` in the overlay.
//
// So a GETSTATIC of an ART-absent static of an ART-resident owner serves the overlay the
// interpreted `<clinit>` populated, instead of throwing NoSuchFieldError, and memoises the miss.
// An ART-present baseline static still resolves ART's identity (the dual-identity contract is
// untouched), and an R-class resource id still raises the actionable reinstall error.
class ComposableSingletonsRenamedFieldTest {

  /** The `ComposableLambda` the interpreted `<clinit>` stored under the NEW field name. */
  private val reloadedLambda = Any()

  /** What ART would answer for a field it actually declares. */
  private val artHeldValue = Any()

  /**
   * ART holds the pre-edit `ComposableSingletons$FooKt`: it declares [OLD_FIELD] and nothing
   * else, exactly like the install-time DEX. Reading [NEW_FIELD] raises the same
   * `NoSuchFieldError` `ReflectionArtBridge.field(...)` raises on the device.
   */
  private inner class StaleSingletonsBridge(
    private val artResident: Boolean = true,
  ) : StubArtBridge() {
    var artReads = 0

    override fun getStaticField(ownerInternalName: String, name: String, descriptor: String): Any? {
      artReads++
      if (name == OLD_FIELD) return artHeldValue
      throw NoSuchFieldError("field $ownerInternalName.$name not found")
    }

    override fun loadArtClass(internalName: String): Class<*> =
      if (artResident) Any::class.java else throw ClassNotFoundException(internalName)
  }

  /** `ComposableSingletons$FooKt` after the edit: it declares both names as statics. */
  private fun reloadedSingletonsClass(owner: String = OWNER): InterpretedClass {
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL
      name = owner
      superName = "java/lang/Object"
      listOf(OLD_FIELD, NEW_FIELD).forEach {
        fields.add(FieldNode(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC, it, DESC, null, null))
      }
    }
    return InterpretedClass(cn)
  }

  /** A host method whose body is just `GETSTATIC owner.field ; ARETURN`, read [times] times. */
  private fun readStaticBody(
    owner: String = OWNER,
    field: String = NEW_FIELD,
    times: Int = 1,
  ): Pair<InterpretedClass, MethodNode> {
    val m = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "test", "()$DESC", null, null)
    m.maxStack = 2
    m.maxLocals = 0
    m.instructions = InsnList().apply {
      repeat(times - 1) {
        add(FieldInsnNode(Opcodes.GETSTATIC, owner, field, DESC))
        add(InsnNode(Opcodes.POP))
      }
      add(FieldInsnNode(Opcodes.GETSTATIC, owner, field, DESC))
      add(InsnNode(Opcodes.ARETURN))
    }
    m.tryCatchBlocks = mutableListOf()
    val host = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = "com/x/ExampleHomeKt"
      superName = "java/lang/Object"
      methods.add(m)
    }
    return InterpretedClass(host) to m
  }

  private fun run(
    singletons: InterpretedClass,
    bridge: StubArtBridge,
    owner: String = OWNER,
    field: String = NEW_FIELD,
    times: Int = 1,
  ): Any? {
    val ct = ClassTable()
    ct.installNew(singletons)
    val si = StackInterpreter(ct, bridge)
    val (host, method) = readStaticBody(owner, field, times)
    ct.installNew(host)
    return si.interpret(host, method, emptyArray())
  }

  @Test
  fun `a renamed ComposableSingletons lambda field serves the reloaded overlay instead of crashing`() {
    val singletons = reloadedSingletonsClass()
    // The interpreted `<clinit>` re-ran (exact body fingerprint) and stored the new lambda…
    singletons.staticFields[NEW_FIELD] = reloadedLambda
    // …but the compose-noise-tolerant fingerprint normalised `lambda$<key>`, so the swap did
    // not mark the clinit changed. This precondition is what routes the read to ART first.
    assertEquals(
      "precondition: a pure `lambda\$<key>` rename is denoised away, so staticInitReloaded stays false",
      false,
      singletons.staticInitReloaded,
    )

    val result = run(singletons, StaleSingletonsBridge())

    assertSame(
      "GETSTATIC of a static ART does not declare must serve the interpreted `<clinit>`'s value " +
        "(ART cannot gain a static at reload time, so asking ART for it throws NoSuchFieldError)",
      reloadedLambda,
      result,
    )
  }

  @Test
  fun `an ART-present baseline static still resolves ART identity`() {
    // Guard: the `compositionLocalOf` dual-identity contract must hold alongside the overlay fallback.
    val singletons = reloadedSingletonsClass()
    val interpSecondInstance = Any()
    singletons.staticFields[OLD_FIELD] = interpSecondInstance

    val result = run(singletons, StaleSingletonsBridge(), field = OLD_FIELD)

    assertSame(
      "a baseline static that ART DOES declare must keep resolving ART's one identity",
      artHeldValue,
      result,
    )
    assertNotSame("must not regress to the interp overlay's second identity", interpSecondInstance, result)
  }

  @Test
  fun `the ART miss is memoised so the hierarchy walk is paid once`() {
    val singletons = reloadedSingletonsClass()
    singletons.staticFields[NEW_FIELD] = reloadedLambda
    val bridge = StaleSingletonsBridge()

    // A hoisted lambda is read on every recomposition; the miss costs a full hierarchy walk
    // plus a thrown NoSuchFieldError, so it must not be re-paid per read.
    val result = run(singletons, bridge, times = 4)

    assertSame(reloadedLambda, result)
    assertEquals("ART must be probed exactly once for a known-absent static", 1, bridge.artReads)
    assertTrue("the miss must be recorded on the class", NEW_FIELD in singletons.artAbsentStatics)
  }

  @Test
  fun `a missing resource id still raises the actionable reinstall error`() {
    // Carve-out: serving the JVM default for an absent `R$string` id would silently render the
    // wrong resource. ReflectionArtBridge's "APK reinstall required" diagnostic must survive.
    val r = reloadedSingletonsClass(R_OWNER)
    r.staticFields[NEW_FIELD] = reloadedLambda

    try {
      run(r, StaleSingletonsBridge(), owner = R_OWNER)
      fail("an R-class field ART does not declare must still raise NoSuchFieldError")
    } catch (e: NoSuchFieldError) {
      assertTrue("the R diagnostic must name the field", e.message!!.contains(NEW_FIELD))
    }
  }

  @Test
  fun `an ART failure that is not a missing field is never swallowed`() {
    val singletons = reloadedSingletonsClass()
    singletons.staticFields[NEW_FIELD] = reloadedLambda
    val angry = object : StubArtBridge() {
      override fun getStaticField(ownerInternalName: String, name: String, descriptor: String): Any? =
        throw IllegalStateException("ART is on fire")

      override fun loadArtClass(internalName: String): Class<*> = Any::class.java
    }

    try {
      run(singletons, angry)
      fail("a non-NoSuchFieldError ART failure must propagate, not fall through to the overlay")
    } catch (e: IllegalStateException) {
      assertEquals("ART is on fire", e.message)
    }
  }

  private companion object {
    const val OWNER = "com/x/ComposableSingletons\$ExampleHomeKt"
    const val R_OWNER = "com/x/R\$string"

    /** the pre-edit durable key, still the only one ART knows */
    const val OLD_FIELD = "lambda\$-1878788567"

    /** the post-edit durable key the reloaded class reads */
    const val NEW_FIELD = "lambda\$632521759"
    const val DESC = "Ljava/lang/Object;"
  }
}
