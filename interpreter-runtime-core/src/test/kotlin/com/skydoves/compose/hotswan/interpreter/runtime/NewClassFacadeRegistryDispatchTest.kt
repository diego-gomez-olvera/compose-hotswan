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
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.VarInsnNode

/**
 * Brand-new classes added in one reload must resolve from the HotSwan registry, never from ART.
 *
 * The shape: a hot-reloaded `@Composable`'s `remember { }` lambda constructs a brand-new
 * `class RadialEmitter(cfg: NebulaConfig) : Emitter(cfg)` (whose `<init>` delegates to a registered,
 * brand-new abstract super's `<init>`) and calls helpers on a brand-new top-level facade
 * `NebulaModelKt`. All of them are registered in the same reload and are absent from the installed
 * APK DEX, which [DexAbsentArtBridge] models by throwing `ClassNotFoundException` from
 * `loadArtClass`.
 *
 * Contracts pinned here:
 *  - a registered brand-new facade's static resolves from the registry (`invokeStatic` consults
 *    `findInterpretedClass` first), even though `loadArtClass` would throw; and
 *  - a registered brand-new subclass of a registered brand-new abstract class resolves its full
 *    `<init>` chain (subclass ctor helper plus super ctor helper) in the interpreter.
 *
 * The siblings built here mirror what `copyConstructorsAsStaticHelpers` emits: constructors copied
 * as static `hotswanInit(L<owner>;<ctorArgs>)V` helpers, with the super delegation lowered to an
 * `INVOKESPECIAL <super>.<init>` that the runtime redirects to the super's `hotswanInit` helper.
 * Without those helpers the carrier-`<init>` redirection finds the registered class but no
 * constructor and fails with "not in methodTable" (see the control test).
 */
class NewClassFacadeRegistryDispatchTest {

  private val configOwner = "com/example/nebula/NebulaConfig"
  private val emitterOwner = "com/example/nebula/Emitter"
  private val radialOwner = "com/example/nebula/RadialEmitter"
  private val facadeOwner = "com/example/nebula/NebulaModelKt"

  /**
   * Models a device where none of the brand-new nebula classes are in the installed APK DEX:
   * `loadArtClass` throws `ClassNotFoundException` in the `DexPathList[base.apk…]` shape. Any route
   * to ART for these owners is the bug, so a green test proves the interpreter resolved them from
   * the HotSwan registry.
   */
  private class DexAbsentArtBridge : StubArtBridge() {
    override fun loadArtClass(internalName: String): Class<*> =
      throw ClassNotFoundException(
        "Didn't find class \"${internalName.replace('/', '.')}\" on path: " +
          "DexPathList[[zip file \"/data/app/base.apk\"]]",
      )
  }

  /** `NebulaConfig`: a trivial brand-new carrier holding `density:I`. */
  private fun configSibling(): InterpretedClass {
    // hotswanInit-Np(self, int density): self.density = density
    val ctor = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
      "hotswanInit-Np",
      "(L$configOwner;I)V",
      null,
      null,
    )
    ctor.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    ctor.instructions.add(VarInsnNode(Opcodes.ILOAD, 1))
    ctor.instructions.add(FieldInsnNode(Opcodes.PUTFIELD, configOwner, "density", "I"))
    ctor.instructions.add(InsnNode(Opcodes.RETURN))
    ctor.maxStack = 2
    ctor.maxLocals = 2
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = configOwner
      superName = "java/lang/Object"
      methods.add(ctor)
    }
    return InterpretedClass(cn).also { it.absentFromArt = true }
  }

  /**
   * `abstract class Emitter(cfg: NebulaConfig)`: a brand-new abstract base whose primary ctor stores
   * `cfg` into a field. The compiler emits a `hotswanInit` helper for it too (an abstract class is
   * never `new`'d directly, but a subclass's ctor delegates into it with INVOKESPECIAL).
   */
  private fun emitterSibling(): InterpretedClass {
    // hotswanInit-Ep(self, NebulaConfig cfg): self.cfg = cfg
    val ctor = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
      "hotswanInit-Ep",
      "(L$emitterOwner;L$configOwner;)V",
      null,
      null,
    )
    ctor.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    ctor.instructions.add(VarInsnNode(Opcodes.ALOAD, 1))
    ctor.instructions.add(FieldInsnNode(Opcodes.PUTFIELD, emitterOwner, "cfg", "L$configOwner;"))
    ctor.instructions.add(InsnNode(Opcodes.RETURN))
    ctor.maxStack = 2
    ctor.maxLocals = 2
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC or Opcodes.ACC_ABSTRACT
      name = emitterOwner
      superName = "java/lang/Object"
      methods.add(ctor)
    }
    return InterpretedClass(cn).also { it.absentFromArt = true }
  }

  /**
   * `class RadialEmitter(cfg: NebulaConfig) : Emitter(cfg)`: a brand-new subclass whose
   * `hotswanInit` helper body is:
   *   super.<init>(cfg)  →  INVOKESPECIAL Emitter.<init>(NebulaConfig)V on self
   *   self.spokes = cfg.density * 3
   * The `INVOKESPECIAL Emitter.<init>` is the call that fails with
   * `…RadialEmitter.(…NebulaConfig;)V not in methodTable` when the carrier-`<init>` redirection
   * finds no ctor in the registry.
   */
  private fun radialSibling(): InterpretedClass {
    val ctor = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
      "hotswanInit-Rp",
      "(L$radialOwner;L$configOwner;)V",
      null,
      null,
    )
    // super.<init>(cfg): INVOKESPECIAL on the registered brand-new abstract super.
    ctor.instructions.add(VarInsnNode(Opcodes.ALOAD, 0)) // self (a RadialEmitter carrier)
    ctor.instructions.add(VarInsnNode(Opcodes.ALOAD, 1)) // cfg
    ctor.instructions.add(
      MethodInsnNode(
        Opcodes.INVOKESPECIAL,
        emitterOwner,
        "<init>",
        "(L$configOwner;)V",
        false,
      ),
    )
    // self.spokes = cfg.density * 3: a GETFIELD on the carrier argument `cfg`. A `hotswanInit`
    // helper invocation must pass its arguments as carriers. Coercing them for ART would turn `cfg`
    // into an ART-boundary object and route this GETFIELD through `loadArtClass`, which throws
    // `ClassNotFoundException` for the DEX-absent `NebulaConfig`; as a carrier it reads
    // `cfg.fields["density"]`.
    ctor.instructions.add(VarInsnNode(Opcodes.ALOAD, 0)) // self
    ctor.instructions.add(VarInsnNode(Opcodes.ALOAD, 1)) // cfg (carrier arg)
    ctor.instructions.add(FieldInsnNode(Opcodes.GETFIELD, configOwner, "density", "I"))
    ctor.instructions.add(LdcInsnNode(3))
    ctor.instructions.add(InsnNode(Opcodes.IMUL))
    ctor.instructions.add(FieldInsnNode(Opcodes.PUTFIELD, radialOwner, "spokes", "I"))
    ctor.instructions.add(InsnNode(Opcodes.RETURN))
    ctor.maxStack = 3
    ctor.maxLocals = 2
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = radialOwner
      superName = emitterOwner
      methods.add(ctor)
    }
    return InterpretedClass(cn).also { it.absentFromArt = true }
  }

  /**
   * `NebulaModelKt`: a brand-new top-level-functions facade. One static helper
   * `spokeCount(RadialEmitter): I` reads `r.spokes`. The `_INTERP` sibling
   * (renamed `NebulaModelKt` for the runtime) carries it verbatim.
   */
  private fun facadeSibling(): InterpretedClass {
    val fn = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
      "spokeCount",
      "(L$radialOwner;)I",
      null,
      null,
    )
    fn.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    fn.instructions.add(FieldInsnNode(Opcodes.GETFIELD, radialOwner, "spokes", "I"))
    fn.instructions.add(InsnNode(Opcodes.IRETURN))
    fn.maxStack = 1
    fn.maxLocals = 1
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL
      name = facadeOwner
      superName = "java/lang/Object"
      methods.add(fn)
    }
    return InterpretedClass(cn).also { it.absentFromArt = true }
  }

  /**
   * The driver, standing in for the interpreted body reached from a `remember { }` lambda:
   *   r = NEW RadialEmitter; DUP; cfg; INVOKESPECIAL RadialEmitter.<init>(cfg)V
   *   return NebulaModelKt.spokeCount(r)            (INVOKESTATIC the facade)
   * `cfg` is itself a brand-new `NebulaConfig` built the same way.
   */
  private fun driver(): Pair<InterpretedClass, MethodNode> {
    val m = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
      "render",
      "()I",
      null,
      null,
    )
    // cfg = NebulaConfig(7)
    m.instructions.add(TypeInsnNode(Opcodes.NEW, configOwner))
    m.instructions.add(InsnNode(Opcodes.DUP))
    m.instructions.add(LdcInsnNode(7))
    m.instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, configOwner, "<init>", "(I)V", false))
    m.instructions.add(VarInsnNode(Opcodes.ASTORE, 0))
    // r = RadialEmitter(cfg)
    m.instructions.add(TypeInsnNode(Opcodes.NEW, radialOwner))
    m.instructions.add(InsnNode(Opcodes.DUP))
    m.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    m.instructions.add(
      MethodInsnNode(Opcodes.INVOKESPECIAL, radialOwner, "<init>", "(L$configOwner;)V", false),
    )
    m.instructions.add(VarInsnNode(Opcodes.ASTORE, 1))
    // return NebulaModelKt.spokeCount(r)
    m.instructions.add(VarInsnNode(Opcodes.ALOAD, 1))
    m.instructions.add(
      MethodInsnNode(Opcodes.INVOKESTATIC, facadeOwner, "spokeCount", "(L$radialOwner;)I", false),
    )
    m.instructions.add(InsnNode(Opcodes.IRETURN))
    m.maxStack = 4
    m.maxLocals = 2
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = "synth/NebulaDriver"
      superName = "java/lang/Object"
      methods.add(m)
    }
    return InterpretedClass(cn) to m
  }

  /**
   * The `_INTERP` shell `extends Any` (a codegen constraint), so the registered `RadialEmitter`'s
   * `superName` is `java/lang/Object`; the compiler stamps the real super onto a
   * `private static final String $hotswanOriginalShape` set in `<clinit>` (`LDC "Emitter|";
   * PUTSTATIC`). This sibling mirrors that emit shape (flat `superName` plus the stamped
   * `<clinit>`), so the test exercises `InterpretedClass.originalShape`'s `<clinit>` decode and the
   * CHECKCAST subtype walk. If either is wrong the CHECKCAST fails with `ClassCastException:
   * InterpreterInstance cannot be cast to …Emitter`.
   */
  private fun radialShellWithStampedShape(): InterpretedClass {
    val ctor = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
      "hotswanInit-Rp",
      "(L$radialOwner;L$configOwner;)V",
      null,
      null,
    )
    ctor.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    ctor.instructions.add(VarInsnNode(Opcodes.ALOAD, 1))
    ctor.instructions.add(
      MethodInsnNode(Opcodes.INVOKESPECIAL, emitterOwner, "<init>", "(L$configOwner;)V", false),
    )
    ctor.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    ctor.instructions.add(VarInsnNode(Opcodes.ALOAD, 1))
    ctor.instructions.add(FieldInsnNode(Opcodes.GETFIELD, configOwner, "density", "I"))
    ctor.instructions.add(LdcInsnNode(3))
    ctor.instructions.add(InsnNode(Opcodes.IMUL))
    ctor.instructions.add(FieldInsnNode(Opcodes.PUTFIELD, radialOwner, "spokes", "I"))
    ctor.instructions.add(InsnNode(Opcodes.RETURN))
    ctor.maxStack = 3
    ctor.maxLocals = 2
    // <clinit>: $hotswanOriginalShape = "<emitterOwner>|"  (super=Emitter, no ifaces)
    val clinit = MethodNode(Opcodes.ASM9, Opcodes.ACC_STATIC, "<clinit>", "()V", null, null)
    clinit.instructions.add(LdcInsnNode("$emitterOwner|"))
    clinit.instructions.add(FieldInsnNode(Opcodes.PUTSTATIC, radialOwner, "\$hotswanOriginalShape", "Ljava/lang/String;"))
    clinit.instructions.add(InsnNode(Opcodes.RETURN))
    clinit.maxStack = 1
    clinit.maxLocals = 0
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = radialOwner
      superName = "java/lang/Object" // ← the flattened shell, like the real emit
      methods.add(ctor)
      methods.add(clinit)
      fields.add(
        org.objectweb.asm.tree.FieldNode(
          Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
          "\$hotswanOriginalShape",
          "Ljava/lang/String;",
          null,
          null, // value=null: Kotlin emits it via <clinit>, not ConstantValue
        ),
      )
    }
    return InterpretedClass(cn).also { it.absentFromArt = true }
  }

  @Test
  fun `flattened _INTERP shell + stamped shape - brand-new subclass carrier passes CHECKCAST to its registered NEW abstract super`() {
    val ct = ClassTable().also {
      it.installNew(configSibling())
      it.installNew(emitterSibling())
      it.installNew(radialShellWithStampedShape())
    }
    // Driver: cfg=NebulaConfig(5); r=RadialEmitter(cfg); CHECKCAST Emitter; read r.spokes.
    // It asserts only that the CHECKCAST does not throw and that spokes was set.
    val m = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "h", "()I", null, null)
    m.instructions.add(TypeInsnNode(Opcodes.NEW, configOwner))
    m.instructions.add(InsnNode(Opcodes.DUP))
    m.instructions.add(LdcInsnNode(5))
    m.instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, configOwner, "<init>", "(I)V", false))
    m.instructions.add(VarInsnNode(Opcodes.ASTORE, 0))
    m.instructions.add(TypeInsnNode(Opcodes.NEW, radialOwner))
    m.instructions.add(InsnNode(Opcodes.DUP))
    m.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    m.instructions.add(
      MethodInsnNode(Opcodes.INVOKESPECIAL, radialOwner, "<init>", "(L$configOwner;)V", false),
    )
    // The op under test: CHECKCAST to the registered brand-new abstract super, a relationship
    // known only through the stamped $hotswanOriginalShape (the shell's superName is
    // java/lang/Object).
    m.instructions.add(TypeInsnNode(Opcodes.CHECKCAST, emitterOwner))
    m.instructions.add(VarInsnNode(Opcodes.ASTORE, 1))
    m.instructions.add(VarInsnNode(Opcodes.ALOAD, 1))
    m.instructions.add(FieldInsnNode(Opcodes.GETFIELD, radialOwner, "spokes", "I"))
    m.instructions.add(InsnNode(Opcodes.IRETURN))
    m.maxStack = 4
    m.maxLocals = 2
    val driverCn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = "synth/ShapeDriver"
      superName = "java/lang/Object"
      methods.add(m)
    }
    val driverIc = InterpretedClass(driverCn)
    ct.installNew(driverIc)
    val interpreter = StackInterpreter(ct, DexAbsentArtBridge())

    val result = interpreter.interpret(driverIc, m, emptyArray())
    assertEquals(
      "a brand-new (DEX-absent) subclass carrier whose registered _INTERP " +
        "shell `extends Any` MUST still pass `CHECKCAST <registered NEW " +
        "abstract super>` via the stamped \$hotswanOriginalShape hierarchy " +
        "(was: ClassCastException: InterpreterInstance cannot be cast to " +
        "…Emitter → silent subtree drop) — spokes = 5*3",
      15,
      result,
    )
  }

  @Test
  fun `brand-new subclass of registered new abstract class resolves full ctor chain (no 'not in methodTable')`() {
    val ct = ClassTable().also {
      it.installNew(configSibling())
      it.installNew(emitterSibling())
      it.installNew(radialSibling())
      it.installNew(facadeSibling())
    }
    val (driverIc, render) = driver().also { ct.installNew(it.first) }
    val interpreter = StackInterpreter(ct, DexAbsentArtBridge())

    // The whole chain (RadialEmitter.<init>, its Emitter.<init> delegation and the facade static)
    // resolves from the registry: NebulaConfig(7) gives spokes = 7*3 = 21, with the `cfg.density`
    // GETFIELD reading the carrier argument rather than ART.
    val result = interpreter.interpret(driverIc, render, emptyArray())
    assertEquals(
      "registered NEW subclass + its registered NEW abstract super + the " +
        "registered NEW facade static must ALL resolve from the HotSwan " +
        "registry (never ART DexPathList) — spokes = cfg.density(7)*3",
      21,
      result,
    )
  }

  /**
   * `RadialEmitter` as the JVM compiler emits it since #33: the super delegation lives
   * alone in `hotswanInit$super(self, cfg)`, and `hotswanInit` calls it with an INVOKESTATIC before its
   * own field stores, so no method holds both the carrier `<init>` and a `NEW`. The runtime needs no
   * knowledge of the split: the INVOKESTATIC resolves on the registered class, and the carrier
   * `INVOKESPECIAL Emitter.<init>` inside it takes the same redirect as before.
   */
  private fun radialSplitSibling(): InterpretedClass {
    val superDesc = "(L$radialOwner;L$configOwner;)V"
    val superFn = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
      "hotswanInit\$super",
      superDesc,
      null,
      null,
    )
    superFn.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    superFn.instructions.add(VarInsnNode(Opcodes.ALOAD, 1))
    superFn.instructions.add(
      MethodInsnNode(Opcodes.INVOKESPECIAL, emitterOwner, "<init>", "(L$configOwner;)V", false),
    )
    superFn.instructions.add(InsnNode(Opcodes.RETURN))
    superFn.maxStack = 2
    superFn.maxLocals = 2
    val ctor = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
      "hotswanInit-Rp",
      "(L$radialOwner;L$configOwner;)V",
      null,
      null,
    )
    ctor.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    ctor.instructions.add(VarInsnNode(Opcodes.ALOAD, 1))
    ctor.instructions.add(MethodInsnNode(Opcodes.INVOKESTATIC, radialOwner, "hotswanInit\$super", superDesc, false))
    // self.spokes = cfg.density * 3
    ctor.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    ctor.instructions.add(VarInsnNode(Opcodes.ALOAD, 1))
    ctor.instructions.add(FieldInsnNode(Opcodes.GETFIELD, configOwner, "density", "I"))
    ctor.instructions.add(LdcInsnNode(3))
    ctor.instructions.add(InsnNode(Opcodes.IMUL))
    ctor.instructions.add(FieldInsnNode(Opcodes.PUTFIELD, radialOwner, "spokes", "I"))
    ctor.instructions.add(InsnNode(Opcodes.RETURN))
    ctor.maxStack = 3
    ctor.maxLocals = 2
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = radialOwner
      superName = emitterOwner
      methods.add(superFn)
      methods.add(ctor)
    }
    return InterpretedClass(cn).also { it.absentFromArt = true }
  }

  @Test
  fun `the split super delegation (hotswanInit super) runs the same chain on the same carrier`() {
    val ct = ClassTable().also {
      it.installNew(configSibling())
      it.installNew(emitterSibling())
      it.installNew(radialSplitSibling())
    }
    // r = RadialEmitter(NebulaConfig(7)); return r.spokes * 100 + r.cfg.density
    val m = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "s", "()I", null, null)
    m.instructions.add(TypeInsnNode(Opcodes.NEW, configOwner))
    m.instructions.add(InsnNode(Opcodes.DUP))
    m.instructions.add(LdcInsnNode(7))
    m.instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, configOwner, "<init>", "(I)V", false))
    m.instructions.add(VarInsnNode(Opcodes.ASTORE, 0))
    m.instructions.add(TypeInsnNode(Opcodes.NEW, radialOwner))
    m.instructions.add(InsnNode(Opcodes.DUP))
    m.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    m.instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, radialOwner, "<init>", "(L$configOwner;)V", false))
    m.instructions.add(VarInsnNode(Opcodes.ASTORE, 1))
    m.instructions.add(VarInsnNode(Opcodes.ALOAD, 1))
    m.instructions.add(FieldInsnNode(Opcodes.GETFIELD, radialOwner, "spokes", "I"))
    m.instructions.add(LdcInsnNode(100))
    m.instructions.add(InsnNode(Opcodes.IMUL))
    m.instructions.add(VarInsnNode(Opcodes.ALOAD, 1))
    m.instructions.add(FieldInsnNode(Opcodes.GETFIELD, emitterOwner, "cfg", "L$configOwner;"))
    m.instructions.add(FieldInsnNode(Opcodes.GETFIELD, configOwner, "density", "I"))
    m.instructions.add(InsnNode(Opcodes.IADD))
    m.instructions.add(InsnNode(Opcodes.IRETURN))
    m.maxStack = 4
    m.maxLocals = 2
    val driverCn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = "synth/SplitDriver"
      superName = "java/lang/Object"
      methods.add(m)
    }
    val driverIc = InterpretedClass(driverCn)
    ct.installNew(driverIc)
    val interpreter = StackInterpreter(ct, DexAbsentArtBridge())

    assertEquals(
      "spokes (7*3) set by the helper, and Emitter.cfg set on the SAME carrier by the super helper " +
        "reached through hotswanInit\$super: 21*100 + 7",
      2107,
      interpreter.interpret(driverIc, m, emptyArray()),
    )
  }

  /**
   * Negative control: `RadialEmitter`/`Emitter` are registered (so `ic != null`) but their
   * `_INTERP` siblings carry no `hotswanInit` ctor helper. The carrier-`<init>` redirection finds
   * the registered class but no ctor and throws `IllegalStateException: interp <init>:
   * …RadialEmitter.(…NebulaConfig;)V not in methodTable`. Next to the green tests above, this shows
   * the failure comes from a missing helper, not from the ART-versus-registry resolution order.
   */
  @Test
  fun `control - registered NEW subclass with NO ctor helper throws 'not in methodTable'`() {
    fun bare(name: String, sup: String): InterpretedClass {
      val cn = ClassNode().apply {
        version = Opcodes.V17
        access = Opcodes.ACC_PUBLIC
        this.name = name
        superName = sup
      }
      return InterpretedClass(cn).also { it.absentFromArt = true }
    }
    val ct = ClassTable().also {
      it.installNew(bare(configOwner, "java/lang/Object"))
      it.installNew(bare(emitterOwner, "java/lang/Object"))
      it.installNew(bare(radialOwner, emitterOwner))
    }
    // driver: cfg = NebulaConfig(7); r = RadialEmitter(cfg)
    val m = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "g", "()V", null, null)
    m.instructions.add(TypeInsnNode(Opcodes.NEW, configOwner))
    m.instructions.add(InsnNode(Opcodes.DUP))
    m.instructions.add(LdcInsnNode(7))
    m.instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, configOwner, "<init>", "(I)V", false))
    m.instructions.add(VarInsnNode(Opcodes.ASTORE, 0))
    m.instructions.add(TypeInsnNode(Opcodes.NEW, radialOwner))
    m.instructions.add(InsnNode(Opcodes.DUP))
    m.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    m.instructions.add(
      MethodInsnNode(Opcodes.INVOKESPECIAL, radialOwner, "<init>", "(L$configOwner;)V", false),
    )
    m.instructions.add(InsnNode(Opcodes.RETURN))
    m.maxStack = 3
    m.maxLocals = 1
    val driverCn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = "synth/NoHelperDriver"
      superName = "java/lang/Object"
      methods.add(m)
    }
    val driverIc = InterpretedClass(driverCn)
    ct.installNew(driverIc)
    val interpreter = StackInterpreter(ct, DexAbsentArtBridge())

    try {
      interpreter.interpret(driverIc, m, emptyArray())
      fail("expected the 'not in methodTable' failure for a registered NEW class with no ctor helper")
    } catch (e: IllegalStateException) {
      assertTrue(
        "must be the exact 'interp <init>: …NebulaConfig;)V not in methodTable' failure " +
          "(got: ${e.message})",
        e.message?.contains("not in methodTable") == true &&
          e.message?.contains(configOwner) == true,
      )
    }
  }

  @Test
  fun `registered brand-new Kt facade static resolves from registry, not CNFE via ART DexPathList`() {
    val ct = ClassTable().also {
      it.installNew(configSibling())
      it.installNew(emitterSibling())
      it.installNew(radialSibling())
      it.installNew(facadeSibling())
    }
    // A driver that does only the facade INVOKESTATIC, on a carrier built directly, which isolates
    // the `NebulaModelKt` resolution from the `<init>` chain.
    val m = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
      "f",
      "()I",
      null,
      null,
    )
    m.instructions.add(TypeInsnNode(Opcodes.NEW, configOwner))
    m.instructions.add(InsnNode(Opcodes.DUP))
    m.instructions.add(LdcInsnNode(3))
    m.instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, configOwner, "<init>", "(I)V", false))
    m.instructions.add(VarInsnNode(Opcodes.ASTORE, 0))
    m.instructions.add(TypeInsnNode(Opcodes.NEW, radialOwner))
    m.instructions.add(InsnNode(Opcodes.DUP))
    m.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    m.instructions.add(
      MethodInsnNode(Opcodes.INVOKESPECIAL, radialOwner, "<init>", "(L$configOwner;)V", false),
    )
    m.instructions.add(
      MethodInsnNode(Opcodes.INVOKESTATIC, facadeOwner, "spokeCount", "(L$radialOwner;)I", false),
    )
    m.instructions.add(InsnNode(Opcodes.IRETURN))
    m.maxStack = 4
    m.maxLocals = 1
    val driverCn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = "synth/FacadeOnlyDriver"
      superName = "java/lang/Object"
      methods.add(m)
    }
    val driverIc = InterpretedClass(driverCn)
    ct.installNew(driverIc)
    val interpreter = StackInterpreter(ct, DexAbsentArtBridge())

    val result = interpreter.interpret(driverIc, m, emptyArray())
    assertEquals(
      "INVOKESTATIC on a registered brand-new …Kt facade (absent from APK " +
        "DEX) must resolve from the HotSwan registry, NOT ClassNotFoundException " +
        "via ART DexPathList (StackInterpreter.kt:2572) — NebulaConfig(3)→3*3=9",
      9,
      result,
    )
  }

  /**
   * Robustness net: when a K2 `access$getSpokes$p` synthetic cannot be lifted onto the registered
   * `_INTERP` sibling, a surviving body INVOKESTATICs a synthetic the sibling lacks on a registered,
   * DEX-absent class. `invokeStatic` finds the class but not the method and falls through to
   * `invokeArtOrIgnoreUnknown`, where `loadArtClass` throws `ClassNotFoundException` (a class
   * resolution failure, so the `NoSuchMethodError` net does not apply). The scoped
   * `ClassNotFoundException`/`NoClassDefFoundError` catch there soft-degrades like the
   * `NoSuchMethodError` path: it pushes the return descriptor's type default (`I` gives 0), so the
   * subtree renders instead of crashing a later subcompose.
   */
  /**
   * Models the real `ReflectionArtBridge.invoke`, whose first step for any INVOKE* opcode is
   * `loadArtClass(owner)`: for a DEX-absent owner the `ClassNotFoundException` (DexPathList shape)
   * surfaces from `invoke()` itself. ([StubArtBridge.invoke] throws `NotImplementedError` before
   * any `loadArtClass`, so it cannot model this path.)
   */
  private class CnfeOnInvokeArtBridge : StubArtBridge() {
    override fun invoke(
      opcode: Int,
      ownerInternalName: String,
      name: String,
      descriptor: String,
      receiver: Any?,
      args: Array<Any?>,
    ): Any? = throw ClassNotFoundException(
      "Didn't find class \"${ownerInternalName.replace('/', '.')}\" on path: " +
        "DexPathList[[zip file \"/data/app/base.apk\"]]",
    )
  }

  @Test
  fun `unliftable access synthetic on a registered DEX-absent owner soft-degrades, not FATAL`() {
    // `spokeCount()I` body INVOKESTATICs the (deliberately absent) K2 accessor.
    val sc = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
      "spokeCount",
      "(L$radialOwner;)I",
      null,
      null,
    )
    sc.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    sc.instructions.add(
      MethodInsnNode(
        Opcodes.INVOKESTATIC,
        radialOwner,
        "access\$getSpokes\$p",
        "(L$radialOwner;)I",
        false,
      ),
    )
    sc.instructions.add(InsnNode(Opcodes.IRETURN))
    sc.maxStack = 1
    sc.maxLocals = 1
    // The registered `RadialEmitter` sibling carries `spokeCount` but not `access$getSpokes$p`:
    // the unliftable-synthetic gap.
    val radialCn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = radialOwner
      superName = "java/lang/Object"
      methods.add(sc)
    }
    val ct = ClassTable().also {
      it.installNew(InterpretedClass(radialCn).also { ic -> ic.absentFromArt = true })
    }
    // Driver: r = RadialEmitter carrier (built directly, no ctor needed for the
    // accessor path); return RadialEmitter.spokeCount(r).
    val m = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "f", "()I", null, null)
    m.instructions.add(TypeInsnNode(Opcodes.NEW, radialOwner))
    m.instructions.add(InsnNode(Opcodes.DUP))
    m.instructions.add(
      MethodInsnNode(Opcodes.INVOKESTATIC, radialOwner, "spokeCount", "(L$radialOwner;)I", false),
    )
    m.instructions.add(InsnNode(Opcodes.IRETURN))
    m.maxStack = 3
    m.maxLocals = 0
    val driverCn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = "synth/SoftDegradeDriver"
      superName = "java/lang/Object"
      methods.add(m)
    }
    val driverIc = InterpretedClass(driverCn)
    ct.installNew(driverIc)
    val interpreter = StackInterpreter(ct, CnfeOnInvokeArtBridge())

    // Must not throw ClassNotFoundException: soft-degrades to 0 (the type default for `I`) so the
    // surrounding subcompose keeps rendering.
    val result = interpreter.interpret(driverIc, m, emptyArray())
    assertEquals(
      "an unliftable `access\$getSpokes\$p` synthetic on a registered " +
        "DEX-absent owner must soft-degrade (return-desc default for `I` = 0), " +
        "NOT propagate ClassNotFoundException → FATAL on subcompose",
      0,
      result,
    )
  }

  /**
   * Scope guard for the net above: a `ClassNotFoundException` for an owner that is not registered
   * (a genuinely absent dependency, not a brand-new HotSwan class) must still propagate so the
   * developer sees it. The net is scoped to `classTable.findInterpretedClass(owner) != null`.
   */
  @Test
  fun `CNFE for an unregistered owner still propagates (net is scoped to registered classes)`() {
    val unregisteredOwner = "com/example/nebula/NotRegisteredHelperKt"
    val sc = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
      "spokeCount",
      "(L$radialOwner;)I",
      null,
      null,
    )
    sc.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    sc.instructions.add(
      // Owner is not in the registry, so it is not a brand-new HotSwan class.
      MethodInsnNode(Opcodes.INVOKESTATIC, unregisteredOwner, "compute", "(L$radialOwner;)I", false),
    )
    sc.instructions.add(InsnNode(Opcodes.IRETURN))
    sc.maxStack = 1
    sc.maxLocals = 1
    val radialCn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = radialOwner
      superName = "java/lang/Object"
      methods.add(sc)
    }
    val ct = ClassTable().also {
      it.installNew(InterpretedClass(radialCn).also { ic -> ic.absentFromArt = true })
    }
    val m = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "f", "()I", null, null)
    m.instructions.add(TypeInsnNode(Opcodes.NEW, radialOwner))
    m.instructions.add(InsnNode(Opcodes.DUP))
    m.instructions.add(
      MethodInsnNode(Opcodes.INVOKESTATIC, radialOwner, "spokeCount", "(L$radialOwner;)I", false),
    )
    m.instructions.add(InsnNode(Opcodes.IRETURN))
    m.maxStack = 3
    m.maxLocals = 0
    val driverCn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = "synth/ScopeGuardDriver"
      superName = "java/lang/Object"
      methods.add(m)
    }
    val driverIc = InterpretedClass(driverCn)
    ct.installNew(driverIc)
    val interpreter = StackInterpreter(ct, CnfeOnInvokeArtBridge())

    try {
      interpreter.interpret(driverIc, m, emptyArray())
      fail("a CNFE for an UNREGISTERED owner must propagate, not be swallowed")
    } catch (e: Throwable) {
      assertTrue(
        "must surface the real ClassNotFoundException for the genuinely-absent " +
          "dependency (got: ${e.javaClass.name}: ${e.message})",
        generateSequence<Throwable>(e) { it.cause }
          .any { it is ClassNotFoundException || it is NoClassDefFoundError },
      )
    }
  }
}
