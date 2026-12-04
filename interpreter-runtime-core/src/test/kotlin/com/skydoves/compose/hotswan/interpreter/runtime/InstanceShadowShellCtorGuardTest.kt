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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.VarInsnNode

/**
 * Instance-shadow `<init>` shell-collision guard.
 *
 * A DI factory in user source (for example a Koin factory returning `PersonListViewModel()`) runs
 * interpreted, so its `new PersonListViewModel()` reaches `StackInterpreter.invokeWithReceiver`'s
 * instance-shadow `<init>` intercept.
 *
 * The real class extends a framework super (`androidx.lifecycle.ViewModel`) and its `<init>()V`
 * initialises fields such as `uiState`. The registered `_INTERP` sibling is gutted by
 * `ClassSplitter.buildInterpShell`: it extends `Object`, declares no fields, and its synthetic
 * primary `<init>()V` is the trivial shell `aload0; invokespecial Object.<init>()V; return`. That
 * `()V` collides with the user's no-arg constructor descriptor, so running it against an
 * Unsafe-allocated real instance would leave `uiState` unset; a later `getUiState()` would return
 * `null` and `collectAsStateWithLifecycle(null)` would throw (a blank screen).
 *
 * The guard detects that the sibling `<init>` is the synthetic shell and that the real ART class has
 * a non-`Object` super, and then falls through to the native ART `<init>` (`Constructor.newInstance`)
 * so DI builds a correct instance.
 *
 * Boundaries pinned here:
 *  - the shell detector accepts only the trivial shell shape (any PUTFIELD, extra call or
 *    non-`Object` super means not a shell), and
 *  - the guard trips only when the real ART super is non-`Object`; an `Object`-super real class (a
 *    data class or pure shape) keeps the existing instance-shadow path.
 */
class InstanceShadowShellCtorGuardTest {

  // ─── Real JVM test doubles standing in for the DEX-resident ART class ──────

  /** A "framework" super (stands in for `androidx.lifecycle.ViewModel`). */
  @Suppress("unused")
  open class FrameworkBase

  /**
   * The genuine user class: framework (non-`Object`) super + a
   * constructor-initialised field. Its real `<init>()V` must run for `state`
   * to be non-null (mirrors `PersonListViewModel.uiState`).
   */
  @Suppress("unused")
  class FrameworkSub : FrameworkBase() {
    @JvmField val state: String = "constructed-by-real-ctor"
  }

  /** An `Object`-super user class with a real field-initialising ctor: the
   *  control (the guard must not trip; the existing path is unaffected). */
  @Suppress("unused")
  class PlainData {
    @JvmField val tag: String = "plain"
  }

  private val frameworkSubInternal = FrameworkSub::class.java.name.replace('.', '/')
  private val plainDataInternal = PlainData::class.java.name.replace('.', '/')

  /**
   * Bridge resolving the real test classes and running the genuine
   * `Constructor.newInstance()` for `INVOKESPECIAL <init>` (models
   * `ReflectionArtBridge` for the DEX-resident class). Everything else keeps
   * [StubArtBridge]'s hard-fail so an unexpected ART touch is loud.
   */
  private class RealCtorBridge : StubArtBridge() {
    override fun loadArtClass(internalName: String): Class<*> =
      Class.forName(internalName.replace('/', '.'))

    override fun invoke(
      opcode: Int,
      ownerInternalName: String,
      name: String,
      descriptor: String,
      receiver: Any?,
      args: Array<Any?>,
    ): Any? {
      require(name == "<init>" && receiver == null) {
        "RealCtorBridge only models Constructor.newInstance: $name"
      }
      val cls = loadArtClass(ownerInternalName)
      val ctor = cls.declaredConstructors.first {
        Type.getConstructorDescriptor(it) == descriptor
      }
      ctor.isAccessible = true
      return ctor.newInstance(*args)
    }
  }

  // ─── Builders ─────────────────────────────────────────────────────────────

  /** The synthetic `buildInterpShell` no-op `<init>()V`:
   *  `aload0; invokespecial Object.<init>()V; return`. */
  private fun shellInitCtor(): MethodNode {
    val m = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
    m.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    m.instructions.add(
      MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false),
    )
    m.instructions.add(InsnNode(Opcodes.RETURN))
    m.maxStack = 1
    m.maxLocals = 1
    return m
  }

  /** A non-shell `<init>()V`: shell prologue + a real `PUTFIELD` (state init). */
  private fun fieldInitCtor(ownerInternal: String): MethodNode {
    val m = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
    m.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    m.instructions.add(
      MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false),
    )
    m.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    m.instructions.add(org.objectweb.asm.tree.LdcInsnNode("x"))
    m.instructions.add(
      FieldInsnNode(Opcodes.PUTFIELD, ownerInternal, "f", "Ljava/lang/String;"),
    )
    m.instructions.add(InsnNode(Opcodes.RETURN))
    m.maxStack = 2
    m.maxLocals = 1
    return m
  }

  /** Gutted `_INTERP` sibling: `extends Object`, no fields, only the shell
   *  `<init>()V`, exactly what `buildInterpShell` emits. Registered for
   *  [forInternalName] so the instance-shadow intercept resolves it. */
  private fun guttedSibling(forInternalName: String): InterpretedClass {
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = forInternalName
      superName = "java/lang/Object"
      methods.add(shellInitCtor())
    }
    return InterpretedClass(cn).also { it.absentFromArt = false }
  }

  private fun newInterpreter(bridge: ArtBridge, sibling: InterpretedClass): StackInterpreter {
    val ct = ClassTable().also { it.installNew(sibling) }
    return StackInterpreter(ct, bridge)
  }

  /** A driver method that does `NEW <owner>; DUP; INVOKESPECIAL <owner>.<init>()V`
   *  (exactly the bytecode a DI factory's `new PersonListViewModel()` lowers
   *  to), then returns the constructed instance. */
  private fun newInstanceDriver(ownerInternal: String): Pair<InterpretedClass, MethodNode> {
    val m = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
      "build",
      "()Ljava/lang/Object;",
      null,
      null,
    )
    m.instructions.add(TypeInsnNode(Opcodes.NEW, ownerInternal))
    m.instructions.add(InsnNode(Opcodes.DUP))
    m.instructions.add(
      MethodInsnNode(Opcodes.INVOKESPECIAL, ownerInternal, "<init>", "()V", false),
    )
    m.instructions.add(InsnNode(Opcodes.ARETURN))
    m.maxStack = 2
    m.maxLocals = 0
    val driverClass = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = "synth/Driver"
      superName = "java/lang/Object"
      methods.add(m)
    }
    return InterpretedClass(driverClass) to m
  }

  private fun invokeIsTrivialShellCtor(interpreter: StackInterpreter, ctor: MethodNode): Boolean {
    val fn = StackInterpreter::class.java.getDeclaredMethod("isTrivialShellCtor", MethodNode::class.java)
    fn.isAccessible = true
    return fn.invoke(interpreter, ctor) as Boolean
  }

  // ─── 1. predicate: trivial shell vs. real field-init ctor ─────────────────

  @Test fun `isTrivialShellCtor recognises the synthetic shell and rejects a field-init ctor`() {
    val sibling = guttedSibling(frameworkSubInternal)
    val interpreter = newInterpreter(RealCtorBridge(), sibling)

    assertTrue(
      "the buildInterpShell `aload0; invokespecial Object.<init>; return` is the trivial shell",
      invokeIsTrivialShellCtor(interpreter, shellInitCtor()),
    )
    assertFalse(
      "a ctor with a PUTFIELD carries real initialisation — NOT a gutted shell",
      invokeIsTrivialShellCtor(interpreter, fieldInitCtor(frameworkSubInternal)),
    )
  }

  // ─── 2. gutted sibling + framework super ⇒ native ctor used ───────────────

  @Test fun `gutted shell sibling with framework-super real class does NOT run the shell — native ctor constructs the instance`() {
    val sibling = guttedSibling(frameworkSubInternal)
    val interpreter = newInterpreter(RealCtorBridge(), sibling)
    val driver = newInstanceDriver(frameworkSubInternal)
    interpreter.javaClass // touch, keep ref

    // `new FrameworkSub()`: running the gutted shell `<init>` on an
    // Unsafe-allocated FrameworkSub would leave `state` null, so the guard
    // falls through to the native ART ctor.
    val result = interpreter.interpret(driver.first, driver.second, emptyArray())

    assertNotNull("native ctor must have constructed a real instance", result)
    assertTrue(
      "result must be a real FrameworkSub (not an InterpreterInstance / Unsafe-allocated shell)",
      result is FrameworkSub,
    )
    assertEquals(
      "the constructor-initialised field proves the REAL native <init> ran, " +
        "not the gutted no-op shell, which leaves the field null",
      "constructed-by-real-ctor",
      (result as FrameworkSub).state,
    )
  }

  // ─── 3. control: Object-super real class keeps the existing path ──────────

  @Test fun `Object-super real class does NOT trip the guard (existing instance-shadow path preserved)`() {
    // `PlainData` has an `Object` super, so the guard's "real ART super is
    // non-Object" clause is false and it must not trip. The instance-shadow
    // intercept runs the sibling `<init>` against an Unsafe-allocated instance.
    val sibling = guttedSibling(plainDataInternal)
    val unsafeBridge = object : StubArtBridge() {
      override fun loadArtClass(internalName: String): Class<*> =
        Class.forName(internalName.replace('/', '.'))
    }
    val interpreter = newInterpreter(unsafeBridge, sibling)
    val driver = newInstanceDriver(plainDataInternal)

    // Existing path: Unsafe-allocate the real class, run the (here no-op)
    // sibling `<init>` against it. No native Constructor.newInstance (the
    // bridge would NotImplementedError on invoke), no exception.
    val result = interpreter.interpret(driver.first, driver.second, emptyArray())

    assertNotNull("instance-shadow path still produces an instance", result)
    assertTrue(
      "Object-super class still goes through the unchanged instance-shadow intercept",
      result is PlainData,
    )
  }

  // ─── 4. predicate stays false for a non-`<init>` synthetic method ─────────

  @Test fun `isTrivialShellCtor is false for a non-init method even if its body is trivial`() {
    val sibling = guttedSibling(frameworkSubInternal)
    val interpreter = newInterpreter(RealCtorBridge(), sibling)
    val notACtor = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC, "noop", "()V", null, null).apply {
      instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
      instructions.add(
        MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false),
      )
      instructions.add(InsnNode(Opcodes.RETURN))
    }
    assertSame(false, invokeIsTrivialShellCtor(interpreter, notACtor))
  }
}
