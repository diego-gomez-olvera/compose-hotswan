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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.FieldNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.JumpInsnNode
import org.objectweb.asm.tree.LabelNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TableSwitchInsnNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.VarInsnNode
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.Continuation
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext

/**
 * A suspended coroutine resumes on the body it suspended in, never on a body the reload swapped in
 * underneath it.
 *
 * `LaunchedEffect` bodies are index-named anonymous classes stripped from the DEX, so each is an
 * [InterpreterInstance] carrier crossing ART as an [InterpreterContinuationBridge]. A
 * `snapshotFlow { … }.collect { … }` effect parks one at `label = 1`. Inserting a lambda renumbers
 * every later index, and [ClassTable.swapExistingFromBytecode] replaces the method table on the same
 * [InterpretedClass] object the live carrier's `ic` points at, so the next resume would run a
 * different lambda's body against the parked `label`. kotlinc's own state-machine guard
 * (`tableswitch … default: throw IllegalStateException(…)`, or `if (label != 0) throw …` for a body
 * with no suspension points) then throws "call to 'resume' before 'invoke' with coroutine" on a
 * coroutine dispatcher, where nothing catches it.
 *
 * [suspended carrier resumes on the body it suspended in after a reload swaps that class] fails
 * with exactly that exception without the [InterpreterInstance.pinnedInvokeSuspend] pin. The two
 * companions keep the pin narrow: a carrier created after the swap runs the new body, and the
 * never-resumed prototype is never pinned, so `create`-driven effect restart still picks up edits.
 */
class SuspendedCarrierBodyPinTest {

  private companion object {
    /** kotlinc's own message for "this state machine was resumed with a label it never wrote". */
    const val KOTLIN_GUARD_MESSAGE = "call to 'resume' before 'invoke' with coroutine"

    const val COROUTINE_SUSPENDED_OWNER = "kotlin/coroutines/intrinsics/IntrinsicsKt"
  }

  private class NoopInterceptor :
    AbstractCoroutineContextElement(ContinuationInterceptor),
    ContinuationInterceptor {
    override fun <T> interceptContinuation(continuation: Continuation<T>): Continuation<T> = continuation
  }

  /** The carrier's stashed `completion`; records the outcome `BaseContinuationImpl.resumeWith`
   *  forwards once the state machine returns a non-suspended value. */
  private class RecordingCompletion : Continuation<Any?> {
    override val context: CoroutineContext = NoopInterceptor()
    var resumed = false
    var outcome: Result<Any?>? = null
    override fun resumeWith(result: Result<Any?>) {
      resumed = true
      outcome = result
    }
  }

  // ─── the two bodies ──────────────────────────────────────────────────────────

  /**
   * V1: the shape kotlinc emits for a suspend lambda with one suspension point (a
   * `snapshotFlow { … }.collect { … }` effect):
   *
   * ```
   * switch (this.label) {
   *   case 0:  this.label = 1; return COROUTINE_SUSPENDED   // park
   *   case 1:  return "V1-RESUMED"                          // the resume arm
   *   default: throw IllegalStateException("call to 'resume' before 'invoke' with coroutine")
   * }
   * ```
   */
  private fun v1Node(internalName: String): ClassNode = carrierClassNode(internalName).apply {
    val park = LabelNode()
    val resume = LabelNode()
    val guard = LabelNode()
    methods.add(
      invokeSuspendNode {
        add(VarInsnNode(Opcodes.ALOAD, 0))
        add(FieldInsnNode(Opcodes.GETFIELD, internalName, "label", "I"))
        add(TableSwitchInsnNode(0, 1, guard, park, resume))
        add(park)
        add(VarInsnNode(Opcodes.ALOAD, 0))
        add(InsnNode(Opcodes.ICONST_1))
        add(FieldInsnNode(Opcodes.PUTFIELD, internalName, "label", "I"))
        add(
          MethodInsnNode(
            Opcodes.INVOKESTATIC,
            COROUTINE_SUSPENDED_OWNER,
            "getCOROUTINE_SUSPENDED",
            "()Ljava/lang/Object;",
            false,
          ),
        )
        add(InsnNode(Opcodes.ARETURN))
        add(resume)
        add(LdcInsnNode("V1-RESUMED"))
        add(InsnNode(Opcodes.ARETURN))
        add(guard)
        addKotlinStateMachineGuardThrow()
      },
    )
  }

  /**
   * V2: the shape kotlinc emits for a suspend lambda with no suspension points (an added
   * `LaunchedEffect(Unit) { println(…) }`), i.e. the body that inherited V1's class name when the
   * insertion renumbered the lambdas:
   *
   * ```
   * if (this.label != 0) throw IllegalStateException("call to 'resume' before 'invoke' with coroutine")
   * return "V2-DONE"
   * ```
   */
  private fun v2Node(internalName: String): ClassNode = carrierClassNode(internalName).apply {
    val ok = LabelNode()
    methods.add(
      invokeSuspendNode {
        add(VarInsnNode(Opcodes.ALOAD, 0))
        add(FieldInsnNode(Opcodes.GETFIELD, internalName, "label", "I"))
        add(JumpInsnNode(Opcodes.IFEQ, ok))
        addKotlinStateMachineGuardThrow()
        add(ok)
        add(LdcInsnNode("V2-DONE"))
        add(InsnNode(Opcodes.ARETURN))
      },
    )
  }

  /** `NEW IllegalStateException; DUP; LDC <msg>; INVOKESPECIAL <init>; ATHROW`: byte-for-byte the
   *  guard kotlinc plants. */
  private fun InsnList.addKotlinStateMachineGuardThrow() {
    add(TypeInsnNode(Opcodes.NEW, "java/lang/IllegalStateException"))
    add(InsnNode(Opcodes.DUP))
    add(LdcInsnNode(KOTLIN_GUARD_MESSAGE))
    add(
      MethodInsnNode(
        Opcodes.INVOKESPECIAL,
        "java/lang/IllegalStateException",
        "<init>",
        "(Ljava/lang/String;)V",
        false,
      ),
    )
    add(InsnNode(Opcodes.ATHROW))
  }

  /** A DEX-stripped suspend-lambda carrier shell: `extends SuspendLambda`, one `int label` field. */
  private fun carrierClassNode(internalName: String): ClassNode = ClassNode().apply {
    version = Opcodes.V17
    access = Opcodes.ACC_PUBLIC
    name = internalName
    superName = "kotlin/coroutines/jvm/internal/SuspendLambda"
    interfaces = mutableListOf("kotlin/coroutines/Continuation")
    fields = mutableListOf(FieldNode(Opcodes.ACC_PUBLIC, "label", "I", null, null))
    methods = mutableListOf()
  }

  private fun invokeSuspendNode(body: InsnList.() -> Unit): MethodNode = MethodNode(
    Opcodes.ASM9,
    Opcodes.ACC_PUBLIC,
    "invokeSuspend",
    "(Ljava/lang/Object;)Ljava/lang/Object;",
    null,
    null,
  ).apply {
    maxStack = 3
    maxLocals = 2 // [this, result]
    instructions = InsnList().apply(body)
    tryCatchBlocks = mutableListOf()
  }

  private fun ClassNode.toBytes(): ByteArray = ClassWriter(0).also { accept(it) }.toByteArray()

  // ─── the swap hazard ─────────────────────────────────────────────────────────

  @Test fun `suspended carrier resumes on the body it suspended in after a reload swaps that class`() {
    val name = "synth/PinnedEffect\$1"
    val classTable = ClassTable()
    val ic = classTable.installNew(InterpretedClass(v1Node(name)))
    val interpreter = StackInterpreter(classTable, ReflectionArtBridge(javaClass.classLoader))

    val completion = RecordingCompletion()
    val carrier = InterpreterInstance(ic).also { it.fields["completion"] = completion }
    val bridge = interpreter.coerceForArtBoundary(carrier)
    assertNotNull("the carrier must cross ART as a real ContinuationImpl bridge", bridge)
    assertFalse(
      "a suspend carrier must not cross as a Proxy — this test drives the bridge resume path",
      java.lang.reflect.Proxy.isProxyClass(bridge!!.javaClass),
    )

    // 1. Start the coroutine: V1 case 0 parks it at label = 1, exactly like a `.collect { }` that
    //    never returns. `resumeWith` sees COROUTINE_SUSPENDED and does not forward to `completion`.
    @Suppress("UNCHECKED_CAST")
    (bridge as Continuation<Any?>).resumeWith(Result.success(Unit))
    assertEquals("V1 must have parked the carrier at label = 1", 1, carrier.fields["label"])
    assertFalse("a parked coroutine must not have completed", completion.resumed)

    // 2. The reload. `swapExistingFromBytecode` keeps the InterpretedClass identity and replaces
    //    the method table, so `carrier.ic` now points at a class whose `invokeSuspend` is V2's.
    val swapped = classTable.swapExistingFromBytecode(v2Node(name).toBytes())
    assertSame("the swap must preserve InterpretedClass identity (that is the whole hazard)", ic, swapped)
    assertSame("the live carrier still points at that same class", ic, carrier.ic)

    // 3. Resume. Without the pin this runs V2's `if (label != 0) throw` against the parked
    //    label = 1 and kills the process with kotlinc's own guard exception.
    (bridge as Continuation<Any?>).resumeWith(Result.success("emission"))

    assertTrue("the parked coroutine must have been resumed", completion.resumed)
    val outcome = completion.outcome!!
    assertTrue(
      "resuming a parked carrier after a reload must NOT throw — got ${outcome.exceptionOrNull()}",
      outcome.isSuccess,
    )
    assertEquals(
      "the carrier must resume into V1's label-1 arm, not the body the reload swapped in",
      "V1-RESUMED",
      outcome.getOrNull(),
    )
  }

  // ─── the pin is exactly this narrow ──────────────────────────────────────────

  @Test fun `a carrier created after the swap runs the new body`() {
    val name = "synth/PinnedEffectFresh\$1"
    val classTable = ClassTable()
    val ic = classTable.installNew(InterpretedClass(v1Node(name)))
    val interpreter = StackInterpreter(classTable, ReflectionArtBridge(javaClass.classLoader))

    classTable.swapExistingFromBytecode(v2Node(name).toBytes())

    val completion = RecordingCompletion()
    val fresh = InterpreterInstance(ic).also { it.fields["completion"] = completion }

    @Suppress("UNCHECKED_CAST")
    (interpreter.coerceForArtBoundary(fresh) as Continuation<Any?>).resumeWith(Result.success(Unit))

    assertEquals(
      "a carrier that never ran the old body must get the reloaded one",
      "V2-DONE",
      completion.outcome!!.getOrNull(),
    )
  }

  @Test fun `a never-resumed prototype is not pinned`() {
    val name = "synth/PinnedEffectPrototype\$1"
    val classTable = ClassTable()
    val ic = classTable.installNew(InterpretedClass(v1Node(name)))
    val interpreter = StackInterpreter(classTable, ReflectionArtBridge(javaClass.classLoader))

    // The `LaunchedEffect` block instance Compose holds: constructed with a null completion, only
    // ever `create`-d. EffectRestarter re-`create`s exactly this object to restart an edited effect,
    // so pinning it would freeze the user's edit out.
    val prototype = InterpreterInstance(ic)
    classTable.swapExistingFromBytecode(v2Node(name).toBytes())

    assertEquals(
      "an un-resumed prototype must resolve the reloaded body",
      "V2-DONE",
      interpreter.dispatchOnInterpreterInstance(
        prototype,
        INVOKE_SUSPEND_NAME_DESC,
        arrayOf<Any?>(Result.success(Unit)),
      ),
    )
    assertNotNull("…and only then is it pinned", prototype.pinnedInvokeSuspend)
  }
}
