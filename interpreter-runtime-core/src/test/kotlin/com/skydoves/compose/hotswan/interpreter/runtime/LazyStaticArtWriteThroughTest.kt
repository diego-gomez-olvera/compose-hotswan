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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.FieldNode
import org.objectweb.asm.tree.FrameNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.IntInsnNode
import org.objectweb.asm.tree.JumpInsnNode
import org.objectweb.asm.tree.LabelNode
import org.objectweb.asm.tree.MethodNode

/**
 * A static that interpreted code writes and then reads on an ART-resident class reads back what it wrote.
 *
 * `getstatic` of a baseline, never-reloaded static reads ART, so the interpreted `<clinit>`'s second instance stays
 * inert (`BaselineStaticArtIdentityTest`). `putstatic` wrote the overlay for every writer, so a write from ordinary
 * interpreted code was never seen again. Kotlin 2.5's Compose compiler made that every app's first frame: a
 * `ComposableSingletons$<File>Kt` lambda is created lazily in its getter (`if (lambda$k == null) lambda$k = …;
 * return lambda$k`), the interpreted getter read ART's null back, and the first composable given that lambda threw
 * "Parameter specified as non-null is null: … parameter content" and the app showed a blank screen.
 */
class LazyStaticArtWriteThroughTest {

  /** ART's statics of [OWNER], as the DEX twin holds them; [ABSENT] does not exist there. */
  private val artStatics = HashMap<String, Any?>()

  private inner class ArtResidentBridge : ArtBridge by StubArtBridge() {
    override fun loadArtClass(internalName: String): Class<*> =
      if (internalName == OWNER || internalName == ART_REGISTRAR) Any::class.java else throw ClassNotFoundException(internalName)

    override fun initializeArtClass(internalName: String) = Unit

    override fun getStaticField(ownerInternalName: String, name: String, descriptor: String): Any? {
      if (name == ABSENT) throw NoSuchFieldError(name)
      return artStatics[name]
    }

    override fun putStaticField(ownerInternalName: String, name: String, descriptor: String, value: Any?) {
      if (name == ABSENT) throw NoSuchFieldError(name)
      artStatics[name] = value
    }
  }

  /** `getstatic f; ifnonnull L; iconst_1; newarray int; putstatic f; L: getstatic f; areturn`, the 2.5 getter. */
  private fun lazyGetter(name: String, field: String): MethodNode = MethodNode(
    Opcodes.ASM9,
    Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
    name,
    "()Ljava/lang/Object;",
    null,
    null,
  ).apply {
    val done = LabelNode()
    instructions = InsnList().apply {
      add(FieldInsnNode(Opcodes.GETSTATIC, OWNER, field, "Ljava/lang/Object;"))
      add(JumpInsnNode(Opcodes.IFNONNULL, done))
      add(InsnNode(Opcodes.ICONST_1))
      add(IntInsnNode(Opcodes.NEWARRAY, Opcodes.T_INT))
      add(FieldInsnNode(Opcodes.PUTSTATIC, OWNER, field, "Ljava/lang/Object;"))
      add(done)
      add(FrameNode(Opcodes.F_SAME, 0, null, 0, null))
      add(FieldInsnNode(Opcodes.GETSTATIC, OWNER, field, "Ljava/lang/Object;"))
      add(InsnNode(Opcodes.ARETURN))
    }
    tryCatchBlocks = mutableListOf()
    maxStack = 2
    maxLocals = 0
  }

  /** The owner, with [LAZY] (non-final, no initializer), [EAGER] (set by its `<clinit>`) and [ABSENT]. */
  private fun owner(): Pair<InterpretedClass, Map<String, MethodNode>> {
    val methods = mapOf("getLazy" to lazyGetter("getLazy", LAZY), "getAbsent" to lazyGetter("getAbsent", ABSENT))
    val clinit = MethodNode(Opcodes.ASM9, Opcodes.ACC_STATIC, "<clinit>", "()V", null, null).apply {
      instructions = InsnList().apply {
        add(InsnNode(Opcodes.ICONST_1))
        add(IntInsnNode(Opcodes.NEWARRAY, Opcodes.T_INT))
        add(FieldInsnNode(Opcodes.PUTSTATIC, OWNER, EAGER, "Ljava/lang/Object;"))
        add(InsnNode(Opcodes.RETURN))
      }
      tryCatchBlocks = mutableListOf()
      maxStack = 1
      maxLocals = 0
    }
    val readEager = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "getEager", "()Ljava/lang/Object;", null, null).apply {
      instructions = InsnList().apply {
        add(FieldInsnNode(Opcodes.GETSTATIC, OWNER, EAGER, "Ljava/lang/Object;"))
        add(InsnNode(Opcodes.ARETURN))
      }
      tryCatchBlocks = mutableListOf()
      maxStack = 1
      maxLocals = 0
    }
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL
      name = OWNER
      superName = "java/lang/Object"
      for (f in listOf(LAZY, EAGER, ABSENT)) {
        fields.add(FieldNode(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC, f, "Ljava/lang/Object;", null, null))
      }
      this.methods.add(clinit)
      this.methods.addAll(methods.values)
      this.methods.add(readEager)
    }
    return InterpretedClass(cn) to (methods + ("getEager" to readEager))
  }

  /** A class whose `<clinit>` writes [OWNER]'s [EAGER], and a `poke()` that triggers it. */
  private fun registrar(name: String): Pair<InterpretedClass, MethodNode> {
    val clinit = MethodNode(Opcodes.ASM9, Opcodes.ACC_STATIC, "<clinit>", "()V", null, null).apply {
      instructions = InsnList().apply {
        add(InsnNode(Opcodes.ICONST_2))
        add(IntInsnNode(Opcodes.NEWARRAY, Opcodes.T_INT))
        add(FieldInsnNode(Opcodes.PUTSTATIC, OWNER, EAGER, "Ljava/lang/Object;"))
        add(InsnNode(Opcodes.RETURN))
      }
      tryCatchBlocks = mutableListOf()
      maxStack = 1
      maxLocals = 0
    }
    val poke = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "poke", "()V", null, null).apply {
      instructions = InsnList().apply { add(InsnNode(Opcodes.RETURN)) }
      tryCatchBlocks = mutableListOf()
      maxStack = 0
      maxLocals = 0
    }
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      this.name = name
      superName = "java/lang/Object"
      methods.add(clinit)
      methods.add(poke)
    }
    return InterpretedClass(cn) to poke
  }

  /** Calls [target]`.poke()` from an interpreted host, the first active use that runs its `<clinit>`. */
  private fun pokeFromHost(ct: ClassTable, si: StackInterpreter, target: String) {
    val call = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "run", "()V", null, null).apply {
      instructions = InsnList().apply {
        add(org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC, target, "poke", "()V", false))
        add(InsnNode(Opcodes.RETURN))
      }
      tryCatchBlocks = mutableListOf()
      maxStack = 0
      maxLocals = 0
    }
    val host = InterpretedClass(
      ClassNode().apply {
        version = Opcodes.V17
        access = Opcodes.ACC_PUBLIC
        name = "demo/Host"
        superName = "java/lang/Object"
        methods.add(call)
      },
    )
    ct.installNew(host)
    si.interpret(host, call, emptyArray())
  }

  private fun interpreter(): Pair<StackInterpreter, Pair<InterpretedClass, Map<String, MethodNode>>> {
    val ct = ClassTable()
    val owner = owner()
    ct.installNew(owner.first)
    return StackInterpreter(ct, ArtResidentBridge()) to owner
  }

  @Test
  fun `a lazily initialized static reads back what the interpreted getter wrote`() {
    val (si, owner) = interpreter()
    val (ic, m) = owner
    val first = si.interpret(ic, m.getValue("getLazy"), emptyArray())
    assertNotNull("the getter must return the value it just created, not ART's null", first)
    assertSame("the write lands on ART, where native code reads the same field", first, artStatics[LAZY])
    assertSame("a second call finds it and creates nothing", first, si.interpret(ic, m.getValue("getLazy"), emptyArray()))
  }

  @Test
  fun `the interpreted clinit still writes only the overlay, so ART keeps its own instance`() {
    val artHeld = IntArray(1)
    artStatics[EAGER] = artHeld
    val (si, owner) = interpreter()
    val (ic, m) = owner
    assertSame("a baseline static resolves ART's identity", artHeld, si.interpret(ic, m.getValue("getEager"), emptyArray()))
    assertSame("the interpreted <clinit> ran but did not overwrite ART", artHeld, artStatics[EAGER])
    assertEquals("its second instance stays in the overlay", 1, (ic.staticFields[EAGER] as IntArray).size)
  }

  @Test
  fun `another installed class's re-run clinit leaves ART's value alone`() {
    // ART already ran that class's real `<clinit>`; repeating its effect on this static would, for a registry, register
    // a second time.
    val artHeld = IntArray(1)
    artStatics[EAGER] = artHeld
    val ct = ClassTable()
    ct.installNew(owner().first)
    val (registrar, _) = registrar(ART_REGISTRAR)
    ct.installNew(registrar)
    pokeFromHost(ct, StackInterpreter(ct, ArtResidentBridge()), ART_REGISTRAR)
    assertSame("the shadow run must not reach ART", artHeld, artStatics[EAGER])
  }

  @Test
  fun `a class new in this session initializes for real and its writes reach ART`() {
    val artHeld = IntArray(1)
    artStatics[EAGER] = artHeld
    val ct = ClassTable()
    ct.installNew(owner().first)
    val (registrar, _) = registrar("demo/NewRegistrar")
    ct.installNew(registrar)
    pokeFromHost(ct, StackInterpreter(ct, ArtResidentBridge()), "demo/NewRegistrar")
    assertEquals("its <clinit> is the only one there is, so its effect is real", 2, (artStatics[EAGER] as IntArray).size)
  }

  @Test
  fun `a static ART does not declare is written to and read from the overlay`() {
    val (si, owner) = interpreter()
    val (ic, m) = owner
    val first = si.interpret(ic, m.getValue("getAbsent"), emptyArray())
    assertNotNull(first)
    assertSame(first, si.interpret(ic, m.getValue("getAbsent"), emptyArray()))
  }

  private companion object {
    const val OWNER = "demo/ComposableSingletons\$MainKt"
    const val ART_REGISTRAR = "demo/InstalledRegistrar"
    const val LAZY = "lambda\$1"
    const val EAGER = "eager"
    const val ABSENT = "lambda\$moved"
  }
}
