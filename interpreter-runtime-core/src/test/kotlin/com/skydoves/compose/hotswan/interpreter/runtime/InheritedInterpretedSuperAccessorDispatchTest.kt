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
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.FieldNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.VarInsnNode

/**
 * A hot-reload-added concrete subclass of a hot-reload-added **abstract base** reads a
 * `protected val` declared on the base through the compiler-synthesized getter:
 * ```
 * class EmitterConfig(val n: Int, val seed: Int)                                     // new
 * abstract class BalloonEmitter(cfg: EmitterConfig){ protected val baseSeed = cfg.seed }  // new abstract base
 * class FloatingBalloons(cfg): BalloonEmitter(cfg){ fun emit() = (0..count).map{ it + baseSeed } }
 * ```
 * `FloatingBalloons.emit()` emits `INVOKEVIRTUAL FloatingBalloons.getBaseSeed()I`, an inherited
 * synthetic accessor declared on `BalloonEmitter`.
 *
 * Runtime half (this test): `dispatchOnInterpreterInstance` -> `walkInterpreterDispatch` walks the
 * interpreted super-chain, so an inherited interpreted method or accessor resolves against the
 * receiver's registered interpreted supertype, provided the accessor is in the base's `_INTERP`
 * methodTable. Compiler half (ClassSplitter `shouldRewrite`/`isDefaultBackingFieldAccessor`): the
 * default backing-field accessor (origin `DEFAULT_PROPERTY_ACCESSOR`, not `DEFINED`) is rewritten
 * and copied to the abstract base's `_INTERP` sibling; otherwise it would land in no interpreted
 * methodTable and the subtree would be dropped silently.
 *
 * These tests lock the runtime contract: with the base's accessor in its interpreted methodTable,
 * an inherited method or accessor (including through a multi-level abstract chain) resolves on the
 * subclass carrier, and a genuinely DEX-resident super still uses the ART path.
 */
class InheritedInterpretedSuperAccessorDispatchTest {

  private val cfgOwner = "com/example/balloon/EmitterConfig"
  private val baseOwner = "com/example/balloon/BalloonEmitter"
  private val subOwner = "com/example/balloon/FloatingBalloons"

  /** Every brand-new balloon class is DEX-absent, so any route to ART
   *  `loadArtClass` throws the exact `DexPathList` CNFE. A passing test proves
   *  the inherited member resolved via the interpreted super-chain, never ART. */
  private class DexAbsentArtBridge : StubArtBridge() {
    override fun loadArtClass(internalName: String): Class<*> =
      throw ClassNotFoundException(
        "Didn't find class \"${internalName.replace('/', '.')}\" on path: " +
          "DexPathList[[zip file \"/data/app/base.apk\"]]",
      )
  }

  /** `abstract class BalloonEmitter(cfg){ protected val baseSeed = cfg.seed }`:
   *  the synthetic `getBaseSeed()I` is in its `_INTERP` methodTable
   *  (a trivial `return this.baseSeed`). */
  private fun baseClass(): InterpretedClass {
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC or Opcodes.ACC_ABSTRACT
      name = baseOwner
      superName = "java/lang/Object"
      fields.add(FieldNode(Opcodes.ACC_PROTECTED or Opcodes.ACC_FINAL, "baseSeed", "I", null, null))
      // `fun describe() = "seed:" + baseSeed`: an inherited non-accessor
      // interpreted method declared on the abstract base.
      val describe = MethodNode(
        Opcodes.ASM9,
        Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL,
        "describe",
        "()I",
        null,
        null,
      )
      describe.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
      describe.instructions.add(MethodInsnNode(Opcodes.INVOKEVIRTUAL, baseOwner, "getBaseSeed", "()I", false))
      describe.instructions.add(InsnNode(Opcodes.IRETURN))
      describe.maxStack = 1
      describe.maxLocals = 1
      methods.add(describe)
      // synthetic `getBaseSeed()I` → `return this.baseSeed`
      val getter = MethodNode(
        Opcodes.ASM9,
        Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL,
        "getBaseSeed",
        "()I",
        null,
        null,
      )
      getter.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
      getter.instructions.add(FieldInsnNode(Opcodes.GETFIELD, baseOwner, "baseSeed", "I"))
      getter.instructions.add(InsnNode(Opcodes.IRETURN))
      getter.maxStack = 1
      getter.maxLocals = 1
      methods.add(getter)
    }
    return InterpretedClass(cn).also { it.absentFromArt = true }
  }

  /** `class FloatingBalloons(cfg) : BalloonEmitter(cfg){ private val count = cfg.n
   *   fun useSeed() = baseSeed }`: `useSeed()` emits
   *  `INVOKEVIRTUAL FloatingBalloons.getBaseSeed()I` (inherited). superName is
   *  recovered to `BalloonEmitter` exactly as `$hotswanOriginalShape` does on
   *  device; here it is set directly. */
  private fun subClass(): InterpretedClass {
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = subOwner
      superName = baseOwner
      fields.add(FieldNode(Opcodes.ACC_PRIVATE or Opcodes.ACC_FINAL, "count", "I", null, null))
      val useSeed = MethodNode(
        Opcodes.ASM9,
        Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL,
        "useSeed",
        "()I",
        null,
        null,
      )
      useSeed.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
      useSeed.instructions.add(MethodInsnNode(Opcodes.INVOKEVIRTUAL, subOwner, "getBaseSeed", "()I", false))
      useSeed.instructions.add(InsnNode(Opcodes.IRETURN))
      useSeed.maxStack = 1
      useSeed.maxLocals = 1
      methods.add(useSeed)
    }
    return InterpretedClass(cn).also { it.absentFromArt = true }
  }

  // ─── 1. inherited synthetic accessor on the subclass carrier resolves ──────

  @Test
  fun `inherited synthetic getter on a brand-new subclass of a brand-new abstract base resolves via interp super-chain`() {
    val ct = ClassTable().also {
      it.installNew(baseClass())
      it.installNew(subClass())
    }
    val interp = StackInterpreter(ct, DexAbsentArtBridge())
    val inst = InterpreterInstance(ct.findInterpretedClass(subOwner)!!)
    inst.fields["baseSeed"] = 17
    inst.fields["count"] = 6

    // Direct dispatch of the inherited accessor (the device's recompose path).
    val direct = interp.dispatchOnInterpreterInstance(inst, "getBaseSeed()I", arrayOf())
    assertEquals(
      "INVOKEVIRTUAL FloatingBalloons.getBaseSeed()I MUST resolve `getBaseSeed` " +
        "from the registered interpreted supertype BalloonEmitter — no " +
        "`not in interp methodTable`/CNFE/silent drop",
      17,
      direct,
    )
  }

  @Test
  fun `interpreted body INVOKEVIRTUAL of an inherited accessor on the subclass carrier resolves`() {
    val ct = ClassTable().also {
      it.installNew(baseClass())
      it.installNew(subClass())
    }
    val interp = StackInterpreter(ct, DexAbsentArtBridge())
    val inst = InterpreterInstance(ct.findInterpretedClass(subOwner)!!)
    inst.fields["baseSeed"] = 17
    inst.fields["count"] = 6

    // `FloatingBalloons.useSeed()` body: INVOKEVIRTUAL self.getBaseSeed()
    val r = interp.dispatchOnInterpreterInstance(inst, "useSeed()I", arrayOf())
    assertEquals("subclass body reading inherited `baseSeed` must yield the base value", 17, r)
  }

  @Test
  fun `inherited NON-accessor interpreted method declared on the abstract base resolves on the subclass carrier`() {
    val ct = ClassTable().also {
      it.installNew(baseClass())
      it.installNew(subClass())
    }
    val interp = StackInterpreter(ct, DexAbsentArtBridge())
    val inst = InterpreterInstance(ct.findInterpretedClass(subOwner)!!)
    inst.fields["baseSeed"] = 17

    val r = interp.dispatchOnInterpreterInstance(inst, "describe()I", arrayOf())
    assertEquals(
      "`describe()` is declared ONLY on the abstract base; calling it on the " +
        "subclass carrier must resolve through the interpreted super-chain",
      17,
      r,
    )
  }

  // ─── 2. multi-level abstract chain A(abstract) ← B(abstract) ← C ───────────

  @Test
  fun `multi-level abstract chain - inherited accessor declared on the GRANDPARENT resolves on the leaf carrier`() {
    val a = "com/example/m/A"
    val b = "com/example/m/B"
    val c = "com/example/m/C"

    val aCn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC or Opcodes.ACC_ABSTRACT
      name = a
      superName = "java/lang/Object"
      fields.add(FieldNode(Opcodes.ACC_PROTECTED or Opcodes.ACC_FINAL, "root", "I", null, null))
      val g = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, "getRoot", "()I", null, null)
      g.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
      g.instructions.add(FieldInsnNode(Opcodes.GETFIELD, a, "root", "I"))
      g.instructions.add(InsnNode(Opcodes.IRETURN))
      g.maxStack = 1
      g.maxLocals = 1
      methods.add(g)
    }
    val bCn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC or Opcodes.ACC_ABSTRACT
      name = b
      superName = a
    }
    val cCn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = c
      superName = b
    }
    val ct = ClassTable().also {
      it.installNew(InterpretedClass(aCn).also { ic -> ic.absentFromArt = true })
      it.installNew(InterpretedClass(bCn).also { ic -> ic.absentFromArt = true })
      it.installNew(InterpretedClass(cCn).also { ic -> ic.absentFromArt = true })
    }
    val interp = StackInterpreter(ct, DexAbsentArtBridge())
    val inst = InterpreterInstance(ct.findInterpretedClass(c)!!)
    inst.fields["root"] = 42

    val r = interp.dispatchOnInterpreterInstance(inst, "getRoot()I", arrayOf())
    assertEquals(
      "an accessor declared on the abstract GRANDPARENT (A) must resolve on a " +
        "leaf carrier (C) by walking C → B → A interpreted super-chain",
      42,
      r,
    )
  }

  // ─── 3. scope guard: a genuinely DEX-resident super still uses the ART path ─

  @Test
  fun `scope guard - inherited method on a DEX-resident (registered-nowhere) super still routes to ART, not swallowed`() {
    // Subclass is interpreter-resident, but its super is not registered (a
    // genuinely DEX-resident base, e.g. an AndroidX class). The inherited
    // method must not be silently resolved from interp-land; it must fall to
    // the ART-supertype path / loud-fail (developer needs to see a real miss).
    val sub = "com/example/dr/RealSub"
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = sub
      superName = "androidx/lifecycle/ViewModel" // DEX-resident, not registered
    }
    val ct = ClassTable().also { it.installNew(InterpretedClass(cn).also { ic -> ic.absentFromArt = true }) }
    val interp = StackInterpreter(ct, DexAbsentArtBridge())
    val inst = InterpreterInstance(ct.findInterpretedClass(sub)!!)

    try {
      interp.dispatchOnInterpreterInstance(inst, "onCleared()V", arrayOf())
      // If it didn't throw, that's only acceptable via a real ART-supertype
      // default, which the StubArtBridge cannot provide here, so a throw is
      // expected. (The point: it must not be quietly resolved from interp-land.)
      fail(
        "an inherited method whose ONLY declarer is a DEX-resident, " +
          "registered-nowhere super must NOT be silently resolved from " +
          "interp-land — it must surface / route to the ART path",
      )
    } catch (e: Throwable) {
      assertTrue(
        "must surface as the interp-dispatch miss / ART-path failure (got: " +
          "${e.javaClass.name}: ${e.message})",
        e is IllegalStateException || e is ClassNotFoundException ||
          generateSequence<Throwable>(e) { it.cause }.any {
            it is ClassNotFoundException || it is NoClassDefFoundError
          },
      )
    }
  }

  // ─── 4. Swap path: a re-pushed `_INTERP`-stamped subclass keeps its super ───
  //
  // The shipped `_INTERP`-derived subclass extends `Any` (raw `superName = java/lang/Object`) with
  // its real super stamped in `$hotswanOriginalShape`. A swap must decode that stamp the same way
  // the first install does (`InterpretedClass.effectiveShape`, the decoder the constructor uses);
  // taking the raw `superName` would erase the interpreted super-chain and fail with
  // `FloatingBalloons.getBaseSeed()I not in interp methodTable` even though the accessor shipped
  // correctly into the base.

  /** A `_INTERP`-shipped subclass: flat `superName = java/lang/Object`, real
   *  super stamped in `$hotswanOriginalShape` `<clinit>`, exactly the shape the
   *  compiler emits. Carries `useSeed()` (reads inherited `getBaseSeed`). */
  private fun stampedSubBytes(): ByteArray {
    val clinit = MethodNode(Opcodes.ASM9, Opcodes.ACC_STATIC, "<clinit>", "()V", null, null)
    clinit.instructions.add(LdcInsnNode("$baseOwner|"))
    clinit.instructions.add(FieldInsnNode(Opcodes.PUTSTATIC, subOwner, "\$hotswanOriginalShape", "Ljava/lang/String;"))
    clinit.instructions.add(InsnNode(Opcodes.RETURN))
    clinit.maxStack = 1
    clinit.maxLocals = 0
    val useSeed = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, "useSeed", "()I", null, null)
    useSeed.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    useSeed.instructions.add(MethodInsnNode(Opcodes.INVOKEVIRTUAL, subOwner, "getBaseSeed", "()I", false))
    useSeed.instructions.add(InsnNode(Opcodes.IRETURN))
    useSeed.maxStack = 1
    useSeed.maxLocals = 1
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = subOwner
      superName = "java/lang/Object" // flattened shell, like the real emit
      fields.add(FieldNode(Opcodes.ACC_PRIVATE or Opcodes.ACC_FINAL, "count", "I", null, null))
      fields.add(
        FieldNode(
          Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
          "\$hotswanOriginalShape",
          "Ljava/lang/String;",
          null,
          null,
        ),
      )
      methods.add(clinit)
      methods.add(useSeed)
    }
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cn.accept(cw)
    return cw.toByteArray()
  }

  @Test
  fun `re-pushed _INTERP-stamped subclass keeps decoded interp super-chain on swap - inherited accessor still resolves`() {
    val ct = ClassTable()
    ct.installNew(baseClass())
    // First push (install): constructor decodes `$hotswanOriginalShape`.
    val first = ct.installOrSwapFromBytecode(stampedSubBytes())
    assertEquals(
      "precondition: install must decode the stamped super, NOT the flat shell super",
      baseOwner,
      first.superName,
    )

    // Second push of the same FQN = a swap. Taking the raw `superName` here
    // would clobber `_superName` to `java/lang/Object`.
    val swapped = ct.installOrSwapFromBytecode(stampedSubBytes())
    assertEquals(
      "a re-pushed `_INTERP`-stamped subclass " +
        "MUST keep its decoded super (`$baseOwner`) — NOT be clobbered to the " +
        "flat shell `java/lang/Object`, which erased the interpreted super-chain",
      baseOwner,
      swapped.superName,
    )

    val interp = StackInterpreter(ct, DexAbsentArtBridge())
    val inst = InterpreterInstance(ct.findInterpretedClass(subOwner)!!)
    inst.fields["baseSeed"] = 17
    val r = interp.dispatchOnInterpreterInstance(inst, "useSeed()I", arrayOf())
    assertEquals(
      "after the swap, the inherited `getBaseSeed()` must still resolve via the " +
        "preserved interpreted super-chain (was: `not in interp methodTable`)",
      17,
      r,
    )
  }
}
