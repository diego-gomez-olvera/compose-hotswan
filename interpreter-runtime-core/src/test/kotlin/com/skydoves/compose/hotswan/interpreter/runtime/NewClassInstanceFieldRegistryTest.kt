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
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.FieldNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.VarInsnNode

/**
 * GETFIELD/PUTFIELD on brand-new classes added by a structural reload must read the carrier's own
 * storage, even after the carrier crossed the ART boundary.
 *
 * A hot-reloaded `@Composable` does
 * ```
 * class EmitterConfig(val n: Int, val seed: Int)                    // new class, field owner
 * abstract class BalloonEmitter(cfg: EmitterConfig){ protected val baseSeed = cfg.seed }
 * class FloatingBalloons(cfg: EmitterConfig): BalloonEmitter(cfg){ private val count = cfg.n; fun emit()=... }
 * remember { FloatingBalloons(EmitterConfig(6,17)) }.emit()         // GETFIELD count
 * ```
 * All three classes are interpreter-resident (registered this reload) and absent from the installed
 * APK DEX. The `FloatingBalloons` carrier stored into a `remember{}` slot crosses the ART boundary
 * as an [InterpreterOpaqueHolder] (a concrete type with no interface), and on the next
 * recomposition `rememberedValue()` hands the holder back. If `getField` only special-cased a raw
 * `InterpreterInstance` receiver, the holder would fall through to `artBridge.getInstanceField` and
 * `loadArtClass`, and the resulting `ClassNotFoundException` would make Compose silently drop the
 * subtree.
 *
 * Like the CHECKCAST/INSTANCEOF [InterpreterInstance.resolveInstance] unwrap, `getField`/`putField`
 * unwrap the receiver back to the originating carrier and read/write its own field storage; the ART
 * fallback stays only for genuinely DEX-resident owners. `getStatic`/`putStatic` carry the matching
 * `absentFromArt`-scoped guard.
 */
class NewClassInstanceFieldRegistryTest {

  private val configOwner = "com/example/balloon/EmitterConfig"
  private val emitterOwner = "com/example/balloon/BalloonEmitter"
  private val floatingOwner = "com/example/balloon/FloatingBalloons"

  /** Every brand-new balloon class is DEX-absent → any route to ART
   *  `loadArtClass` for them throws the `DexPathList` `ClassNotFoundException`
   *  ART would. A green test proves the read came from the registry/carrier,
   *  never ART. */
  private class DexAbsentArtBridge : StubArtBridge() {
    override fun loadArtClass(internalName: String): Class<*> =
      throw ClassNotFoundException(
        "Didn't find class \"${internalName.replace('/', '.')}\" on path: " +
          "DexPathList[[zip file \"/data/app/base.apk\"]]",
      )

    // The real ReflectionArtBridge.getInstanceField/getStaticField call
    // loadArtClass first; model that so the CNFE surfaces from the field path
    // as it does on ART (StubArtBridge's default throws NotImplementedError
    // before any loadArtClass, which would mask the real failure shape).
    override fun getInstanceField(ownerInternalName: String, receiver: Any, name: String, descriptor: String): Any? =
      loadArtClass(ownerInternalName)

    override fun putInstanceField(ownerInternalName: String, receiver: Any, name: String, descriptor: String, value: Any?): Nothing {
      loadArtClass(ownerInternalName)
      error("unreachable")
    }

    override fun getStaticField(ownerInternalName: String, name: String, descriptor: String): Any? =
      loadArtClass(ownerInternalName)

    override fun putStaticField(ownerInternalName: String, name: String, descriptor: String, value: Any?): Nothing {
      loadArtClass(ownerInternalName)
      error("unreachable")
    }
  }

  /** `class EmitterConfig(val n: Int, val seed: Int)`: brand-new field owner.
   *  No interface anywhere → its carrier crosses ART as an OpaqueHolder. */
  private fun configClass(): InterpretedClass {
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = configOwner
      superName = "java/lang/Object"
      fields.add(FieldNode(Opcodes.ACC_PRIVATE or Opcodes.ACC_FINAL, "n", "I", null, null))
      fields.add(FieldNode(Opcodes.ACC_PRIVATE or Opcodes.ACC_FINAL, "seed", "I", null, null))
    }
    return InterpretedClass(cn).also { it.absentFromArt = true }
  }

  /** `class FloatingBalloons`: brand-new, holds `count:I`; no interface →
   *  OpaqueHolder at the ART boundary (the `remember{}` slot value shape). */
  private fun floatingClass(): InterpretedClass {
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = floatingOwner
      superName = "java/lang/Object"
      fields.add(FieldNode(Opcodes.ACC_PRIVATE or Opcodes.ACC_FINAL, "count", "I", null, null))
    }
    return InterpretedClass(cn).also { it.absentFromArt = true }
  }

  // ─── 1. GETFIELD on an ART-boundary-wrapped brand-new carrier ───────────────

  @Test
  fun `GETFIELD on a brand-new DEX-absent carrier that crossed ART as a holder reads carrier storage, no CNFE`() {
    val cfgIc = configClass()
    val ct = ClassTable().also { it.installNew(cfgIc) }
    val interpreter = StackInterpreter(ct, DexAbsentArtBridge())

    // Build the carrier and seed its fields exactly like the interpreted
    // <init> would (putfield n=6, seed=17), then cross the ART boundary the
    // same way a value stored into a `remember{}` slot does.
    val carrier = InterpreterInstance(cfgIc)
    carrier.fields["n"] = 6
    carrier.fields["seed"] = 17
    val wrapped = interpreter.coerceForArtBoundary(carrier)!!
    assertTrue(
      "precondition: a no-interface brand-new carrier crosses ART as an OpaqueHolder " +
        "(NOT a raw InterpreterInstance) — this is what made getField fall to ART",
      wrapped is InterpreterOpaqueHolder,
    )

    // Interpreted body: `(EmitterConfig cfg) -> cfg.n`, the `.emit()` GETFIELD
    // on the holder that came back from `rememberedValue()`.
    val m = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
      "readN",
      "(L$configOwner;)I",
      null,
      null,
    )
    m.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    m.instructions.add(FieldInsnNode(Opcodes.GETFIELD, configOwner, "n", "I"))
    m.instructions.add(InsnNode(Opcodes.IRETURN))
    m.maxStack = 1
    m.maxLocals = 1
    val driverCn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = "synth/BalloonGetFieldDriver"
      superName = "java/lang/Object"
      methods.add(m)
    }
    val driverIc = InterpretedClass(driverCn)
    ct.installNew(driverIc)

    val result = interpreter.interpret(driverIc, m, arrayOf<Any?>(wrapped))
    assertEquals(
      "GETFIELD <brand-new DEX-absent owner>.n on the ART-boundary holder MUST " +
        "unwrap to the carrier and read carrier.fields[\"n\"] (was: " +
        "ClassNotFoundException via loadArtClass → UndeclaredThrowableException " +
        "→ silent subtree drop)",
      6,
      result,
    )
  }

  // ─── 2. PUTFIELD twin on a wrapped brand-new carrier ────────────────────────

  @Test
  fun `PUTFIELD on a brand-new DEX-absent carrier that crossed ART as a holder writes carrier storage, no CNFE`() {
    val cfgIc = configClass()
    val ct = ClassTable().also { it.installNew(cfgIc) }
    val interpreter = StackInterpreter(ct, DexAbsentArtBridge())

    val carrier = InterpreterInstance(cfgIc)
    carrier.fields["seed"] = 17
    val wrapped = interpreter.coerceForArtBoundary(carrier)!!

    // `(EmitterConfig cfg) -> { cfg.seed = 99; }` then read it back to prove
    // the write landed in the carrier (not ART).
    val m = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
      "bumpSeed",
      "(L$configOwner;)I",
      null,
      null,
    )
    m.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    m.instructions.add(org.objectweb.asm.tree.LdcInsnNode(99))
    m.instructions.add(FieldInsnNode(Opcodes.PUTFIELD, configOwner, "seed", "I"))
    m.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    m.instructions.add(FieldInsnNode(Opcodes.GETFIELD, configOwner, "seed", "I"))
    m.instructions.add(InsnNode(Opcodes.IRETURN))
    m.maxStack = 2
    m.maxLocals = 1
    val driverCn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = "synth/BalloonPutFieldDriver"
      superName = "java/lang/Object"
      methods.add(m)
    }
    val driverIc = InterpretedClass(driverCn)
    ct.installNew(driverIc)

    val result = interpreter.interpret(driverIc, m, arrayOf<Any?>(wrapped))
    assertEquals(
      "PUTFIELD <brand-new DEX-absent owner>.seed on the ART-boundary holder MUST " +
        "write carrier.fields[\"seed\"] (no CNFE via loadArtClass)",
      99,
      result,
    )
    assertEquals(
      "the write must have mutated the ORIGINATING carrier (round-trips back " +
        "via resolveInstance)",
      99,
      carrier.fields["seed"],
    )
  }

  // ─── 3. End to end: build carrier, store in slot-equiv, emit ───────────────

  @Test
  fun `iter4 end-to-end - FloatingBalloons(EmitterConfig(6,17)) crosses ART then emit() reads count=cfg n`() {
    val cfgIc = configClass()
    val fbIc = floatingClass()
    val ct = ClassTable().also {
      it.installNew(cfgIc)
      it.installNew(fbIc)
    }
    val interpreter = StackInterpreter(ct, DexAbsentArtBridge())

    // cfg = EmitterConfig(6, 17); fb = FloatingBalloons(cfg) with count = cfg.n.
    val cfg = InterpreterInstance(cfgIc).also {
      it.fields["n"] = 6
      it.fields["seed"] = 17
    }
    val fb = InterpreterInstance(fbIc).also { it.fields["count"] = cfg.fields["n"] }
    // The `remember{}`-slot escape: the FloatingBalloons carrier crosses
    // ART as a holder and comes back from `rememberedValue()` next recompose.
    val wrappedFb = interpreter.coerceForArtBoundary(fb)!!

    // Interpreted `.emit()` reduced to its field read: `(FloatingBalloons fb) -> fb.count`.
    val emit = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
      "emit",
      "(L$floatingOwner;)I",
      null,
      null,
    )
    emit.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    emit.instructions.add(FieldInsnNode(Opcodes.GETFIELD, floatingOwner, "count", "I"))
    emit.instructions.add(InsnNode(Opcodes.IRETURN))
    emit.maxStack = 1
    emit.maxLocals = 1
    val driverCn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = "synth/BalloonEmitDriver"
      superName = "java/lang/Object"
      methods.add(emit)
    }
    val driverIc = InterpretedClass(driverCn)
    ct.installNew(driverIc)

    val result = interpreter.interpret(driverIc, emit, arrayOf<Any?>(wrappedFb))
    assertEquals(
      "the emitter's field-derived value (count = cfg.n = 6) MUST render — no " +
        "ClassNotFoundException/UndeclaredThrowableException/silent drop",
      6,
      result,
    )
  }

  // ─── 4. Scope guard: a genuinely-absent (unregistered) owner still errors ───

  @Test
  fun `GETFIELD on an unregistered DEX-absent owner still propagates (scoped to carrier unwrap, not registered-name)`() {
    // No class installed → the receiver is not a carrier (a real foreign ART
    // object). resolveInstance returns null → falls to ART → CNFE must surface
    // (the developer needs to see a genuinely-absent dependency).
    val ct = ClassTable()
    val interpreter = StackInterpreter(ct, DexAbsentArtBridge())

    val m = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
      "g",
      "(Ljava/lang/Object;)I",
      null,
      null,
    )
    m.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    m.instructions.add(FieldInsnNode(Opcodes.GETFIELD, "com/example/absent/RealDependency", "x", "I"))
    m.instructions.add(InsnNode(Opcodes.IRETURN))
    m.maxStack = 1
    m.maxLocals = 1
    val driverCn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = "synth/ScopeGuardFieldDriver"
      superName = "java/lang/Object"
      methods.add(m)
    }
    val driverIc = InterpretedClass(driverCn)
    ct.installNew(driverIc)

    try {
      // A plain non-carrier object as receiver → ART path → real CNFE.
      interpreter.interpret(driverIc, m, arrayOf<Any?>(Any()))
      fail("a GETFIELD on a genuinely-absent (non-carrier) owner must propagate, not be swallowed")
    } catch (e: Throwable) {
      assertTrue(
        "must surface the real ClassNotFoundException for the genuinely-absent " +
          "dependency (got: ${e.javaClass.name}: ${e.message})",
        generateSequence<Throwable>(e) { it.cause }
          .any { it is ClassNotFoundException || it is NoClassDefFoundError },
      )
    }
  }

  // ─── 5. GETSTATIC / PUTSTATIC twin coverage on a brand-new DEX-absent owner ─

  @Test
  fun `GETSTATIC and PUTSTATIC on a brand-new DEX-absent owner resolve from interpreter storage, no CNFE`() {
    // `class Holder { @JvmStatic var tally: Int }`: brand-new, DEX-absent.
    // A static the sibling-emit may skip must not route to ART loadArtClass.
    val holderOwner = "com/example/balloon/Tally"
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = holderOwner
      superName = "java/lang/Object"
      fields.add(FieldNode(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "tally", "I", null, null))
    }
    val holderIc = InterpretedClass(cn).also { it.absentFromArt = true }
    val ct = ClassTable().also { it.installNew(holderIc) }
    val interpreter = StackInterpreter(ct, DexAbsentArtBridge())

    // `{ Tally.tally = 41; return Tally.tally; }`
    val m = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "f", "()I", null, null)
    m.instructions.add(org.objectweb.asm.tree.LdcInsnNode(41))
    m.instructions.add(FieldInsnNode(Opcodes.PUTSTATIC, holderOwner, "tally", "I"))
    m.instructions.add(FieldInsnNode(Opcodes.GETSTATIC, holderOwner, "tally", "I"))
    m.instructions.add(InsnNode(Opcodes.IRETURN))
    m.maxStack = 1
    m.maxLocals = 0
    val driverCn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = "synth/TallyDriver"
      superName = "java/lang/Object"
      methods.add(m)
    }
    val driverIc = InterpretedClass(driverCn)
    ct.installNew(driverIc)

    val result = interpreter.interpret(driverIc, m, emptyArray())
    assertEquals(
      "PUTSTATIC/GETSTATIC on a brand-new DEX-absent owner must round-trip " +
        "through ic.staticFields, never ART loadArtClass (CNFE)",
      41,
      result,
    )
  }
}
