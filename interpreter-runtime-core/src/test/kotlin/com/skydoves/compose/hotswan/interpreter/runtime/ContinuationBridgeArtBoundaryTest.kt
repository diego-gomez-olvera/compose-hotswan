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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.VarInsnNode
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.Continuation
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * A DEX-stripped suspend-lambda carrier crosses ART as a real `ContinuationImpl`, so kotlinx
 * intercepts it.
 *
 * A DEX-stripped suspend lambda (a `LaunchedEffect { delay(300); … }` body whose `…$N`
 * continuation class the AGP transform strips from the DEX) is `NEW`-ed as an
 * [InterpreterInstance] and then escapes to ART as a `Continuation`. kotlinx's `intercepted()`
 * intrinsic is `(this as? ContinuationImpl)?.intercepted() ?: this`. A `java.lang.reflect.Proxy`
 * over the `Continuation` interface is not a `ContinuationImpl`, so interception would be skipped,
 * no `DispatchedContinuation` installed, and `delay()` would resume the raw proxy undispatched on
 * the `DefaultExecutor` thread (`CalledFromWrongThreadException`).
 *
 * The carrier therefore crosses as a [kotlin.coroutines.jvm.internal.ContinuationImpl] subclass
 * ([InterpreterContinuationBridge]). This suite checks:
 *  (a) the crossed object is a `ContinuationImpl` (a Proxy fails this);
 *  (b) `intercepted()` returns the context interceptor's wrapped continuation, not the raw
 *      carrier, i.e. native interception fires;
 *  (c) resuming it routes `invokeSuspend` back through the interpreter (and `resumeWith` forwards
 *      the outcome to the stashed `completion`);
 *  plus the kill-switch fallback and the restricted-suspension twin.
 */
class ContinuationBridgeArtBoundaryTest {

  /** A test [ArtBridge] that resolves an internal name to its real ART class via `Class.forName`
   *  (the [StubArtBridge] deliberately throws). Needed because `isSuspendContinuationCarrier`
   *  walks the carrier's ART super (`SuspendLambda`/`ContinuationImpl`) to classify it. */
  private open class ForNameArtBridge : StubArtBridge() {
    override fun loadArtClass(internalName: String): Class<*> =
      Class.forName(internalName.replace('/', '.'))
  }

  /** Records every continuation handed to [interceptContinuation] and the wrapper it returns, plus
   *  any final `resumeWith` outcome, so a test can prove native interception + resume both fired. */
  private class RecordingInterceptor :
    AbstractCoroutineContextElement(ContinuationInterceptor),
    ContinuationInterceptor {
    val intercepted = mutableListOf<Continuation<*>>()
    override fun <T> interceptContinuation(continuation: Continuation<T>): Continuation<T> {
      intercepted += continuation
      // Return a distinct wrapper (what a real DispatchedContinuation does) so the test can assert
      // `intercepted()` handed back the wrapper, not the raw carrier/bridge.
      return WrappedContinuation(continuation)
    }
  }

  private class WrappedContinuation<T>(val delegate: Continuation<T>) : Continuation<T> {
    override val context: CoroutineContext get() = delegate.context
    override fun resumeWith(result: Result<T>) = delegate.resumeWith(result)
  }

  /** The completion the carrier was constructed with: a real ART [Continuation] whose context
   *  carries [interceptor]. Records its final `resumeWith` so (c) can prove the chain forwarded. */
  private class RecordingCompletion(interceptor: RecordingInterceptor) : Continuation<Any?> {
    override val context: CoroutineContext = interceptor
    var resumed = false
    var outcome: Result<Any?>? = null
    override fun resumeWith(result: Result<Any?>) {
      resumed = true
      outcome = result
    }
  }

  /**
   * A synthetic DEX-stripped suspend-lambda carrier: `superName = SuspendLambda` (the real shape
   * kotlinc emits, `SuspendLambda extends ContinuationImpl`) with an interpreter-resident
   * `invokeSuspend(Object)Object` body. The body is `ALOAD 1; ARETURN`: it echoes its `result`
   * argument straight back, which is non-suspended, so `BaseContinuationImpl.resumeWith` will
   * forward the outcome to the stashed `completion` (observable in [RecordingCompletion]).
   */
  private fun buildSuspendLambdaClass(internalName: String): InterpretedClass {
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = internalName
      superName = "kotlin/coroutines/jvm/internal/SuspendLambda"
      interfaces = mutableListOf("kotlin/coroutines/Continuation")
    }
    val invokeSuspend = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC,
      "invokeSuspend",
      "(Ljava/lang/Object;)Ljava/lang/Object;",
      null,
      null,
    ).apply {
      maxStack = 1
      maxLocals = 2 // [this, result]
      instructions = InsnList().apply {
        add(VarInsnNode(Opcodes.ALOAD, 1)) // the `result` arg (boxed kotlin.Result)
        add(InsnNode(Opcodes.ARETURN))
      }
      tryCatchBlocks = mutableListOf()
    }
    cn.methods.add(invokeSuspend)
    return InterpretedClass(cn)
  }

  private fun newInterpreter(ic: InterpretedClass): StackInterpreter {
    val classTable = ClassTable().also { it.installNew(ic) }
    return StackInterpreter(classTable, ForNameArtBridge())
  }

  // ─── (a)+(b)+(c) the core proof ──────────────────────────────────────────────

  @Test fun `suspend-lambda carrier crosses ART boundary as a real ContinuationImpl that intercepts and resumes`() {
    val ic = buildSuspendLambdaClass("synth/HsLaunchedEffect\$1")
    val interpreter = newInterpreter(ic)
    val interceptor = RecordingInterceptor()
    val completion = RecordingCompletion(interceptor)

    val carrier = InterpreterInstance(ic)
    // The `<init>` of a real suspend lambda stashes its `completion` Continuation under "completion";
    // emulate that (the bridge ctor needs a real ART Continuation; its super-ctor reads .context).
    carrier.fields["completion"] = completion

    val crossed = interpreter.coerceForArtBoundary(carrier)
    assertNotNull("the carrier must cross the ART boundary", crossed)

    // (a) A real ContinuationImpl, not a java.lang.reflect.Proxy.
    // `kotlin.coroutines.jvm.internal.ContinuationImpl` is Kotlin-`internal`, so this Kotlin test
    // (a different module) cannot name the type; assert via reflection, as the intrinsic's
    // `as? ContinuationImpl` checks at runtime.
    assertFalse(
      "a suspend-continuation carrier must NOT cross as a java.lang.reflect.Proxy (interception would be skipped)",
      java.lang.reflect.Proxy.isProxyClass(crossed!!.javaClass),
    )
    val continuationImplClass = Class.forName("kotlin.coroutines.jvm.internal.ContinuationImpl")
    assertTrue(
      "the crossed object MUST be a kotlin.coroutines.jvm.internal.ContinuationImpl (a Proxy fails this) — got ${crossed.javaClass}",
      continuationImplClass.isInstance(crossed),
    )

    // (b) Native interception fires. kotlinx's `intercepted()` intrinsic is, literally,
    // `(this as? ContinuationImpl)?.intercepted() ?: this`; that internal extension isn't visible
    // from another module, so we exercise the path it would take for a real ContinuationImpl: the
    // public final `ContinuationImpl.intercepted()` (invoked reflectively). For a Proxy the
    // `as? ContinuationImpl` would be null and the intrinsic would return the raw proxy.
    // Here it must route through the context's ContinuationInterceptor and return its wrapper.
    val interceptedMethod = continuationImplClass.getMethod("intercepted")
    val intercepted = interceptedMethod.invoke(crossed)
    assertTrue(
      "intercepted() must route through the context interceptor (got: ${intercepted?.javaClass})",
      intercepted is WrappedContinuation<*>,
    )
    assertSame(
      "the interceptor must have been handed the bridge itself to wrap",
      crossed,
      (intercepted as WrappedContinuation<*>).delegate,
    )
    assertSame("the interceptor recorded exactly the bridge", crossed, interceptor.intercepted.single())

    // (c) Resuming routes invokeSuspend back through the interpreter; the echoed (non-suspended)
    // outcome is then forwarded by BaseContinuationImpl.resumeWith to the stashed completion.
    @Suppress("UNCHECKED_CAST")
    (crossed as Continuation<Any?>).resumeWith(Result.success("RESUMED"))
    assertTrue("the stashed completion must have been resumed (interpreter invokeSuspend ran)", completion.resumed)
    assertNotNull("completion received an outcome", completion.outcome)

    // Cached once per carrier, exactly like the Proxy `artProxy` field.
    assertSame(
      "the bridge is built once per carrier and cached",
      crossed,
      interpreter.coerceForArtBoundary(carrier),
    )

    // Round-trips back into interpreted code (an interp-side CHECKCAST on the bridge).
    assertSame(
      "resolveInstance unwraps the bridge back to the originating carrier",
      carrier,
      InterpreterInstance.resolveInstance(crossed),
    )
  }

  // ─── kill-switch: -Dhotswan.continuationBridge=false → legacy Proxy path ──────

  @Test fun `kill-switch falls back to the Proxy path`() {
    val prev = System.getProperty("hotswan.continuationBridge")
    System.setProperty("hotswan.continuationBridge", "false")
    try {
      val ic = buildSuspendLambdaClass("synth/HsLaunchedEffectOff\$1")
      val interpreter = newInterpreter(ic)
      val carrier = InterpreterInstance(ic)
      carrier.fields["completion"] = RecordingCompletion(RecordingInterceptor())

      val crossed = interpreter.coerceForArtBoundary(carrier)
      assertNotNull(crossed)
      // With the bridge off, the carrier crosses as the legacy java.lang.reflect.Proxy over its
      // interface set (Continuation inherited via the ART SuspendLambda super-chain).
      assertTrue(
        "with the kill-switch on, the carrier must use the legacy Proxy path (got: ${crossed!!.javaClass})",
        java.lang.reflect.Proxy.isProxyClass(crossed.javaClass),
      )
      assertNull(
        "no bridge should be cached when the kill-switch is on",
        carrier.continuationBridge,
      )
    } finally {
      if (prev == null) System.clearProperty("hotswan.continuationBridge") else System.setProperty("hotswan.continuationBridge", prev)
    }
  }

  // ─── prototype carrier (no completion yet) → Proxy path, not a half-built bridge ──

  @Test fun `prototype carrier without a stashed completion uses the Proxy path`() {
    val ic = buildSuspendLambdaClass("synth/HsProto\$1")
    val interpreter = newInterpreter(ic)
    val carrier = InterpreterInstance(ic) // no "completion" field stashed (the prototype)

    val crossed = interpreter.coerceForArtBoundary(carrier)
    assertNotNull(crossed)
    assertTrue(
      "a prototype carrier (no completion) must fall back to the Proxy path, never a completion-less bridge",
      java.lang.reflect.Proxy.isProxyClass(crossed!!.javaClass),
    )
    assertNull("no bridge cached for a completion-less prototype", carrier.continuationBridge)
  }

  // ─── restricted suspension (sequence{}/iterator{}) → RestrictedContinuationImpl twin ──

  @Test fun `restricted suspend-lambda carrier crosses as the restricted bridge (EmptyCoroutineContext, no interception)`() {
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = "synth/HsSequence\$1"
      superName = "kotlin/coroutines/jvm/internal/RestrictedSuspendLambda"
      interfaces = mutableListOf("kotlin/coroutines/Continuation")
    }
    val invokeSuspend = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC,
      "invokeSuspend",
      "(Ljava/lang/Object;)Ljava/lang/Object;",
      null,
      null,
    ).apply {
      maxStack = 1
      maxLocals = 2
      instructions = InsnList().apply {
        add(VarInsnNode(Opcodes.ALOAD, 1))
        add(InsnNode(Opcodes.ARETURN))
      }
      tryCatchBlocks = mutableListOf()
    }
    cn.methods.add(invokeSuspend)
    val ic = InterpretedClass(cn)
    val interpreter = newInterpreter(ic)

    val carrier = InterpreterInstance(ic)
    // A restricted continuation's completion has an EmptyCoroutineContext (no interceptor).
    carrier.fields["completion"] = object : Continuation<Any?> {
      override val context: CoroutineContext = EmptyCoroutineContext
      override fun resumeWith(result: Result<Any?>) = Unit
    }

    val crossed = interpreter.coerceForArtBoundary(carrier)
    assertNotNull(crossed)
    assertTrue(
      "a RestrictedSuspendLambda carrier must cross as the restricted bridge (got: ${crossed!!.javaClass})",
      crossed is InterpreterRestrictedContinuationBridge,
    )
    // A RestrictedContinuationImpl's context is EmptyCoroutineContext (deliberately not interceptable).
    assertSame(
      "the restricted bridge's context must be EmptyCoroutineContext",
      EmptyCoroutineContext,
      (crossed as Continuation<*>).context,
    )
    assertSame(
      "the restricted bridge round-trips to its carrier",
      carrier,
      InterpreterInstance.resolveInstance(crossed),
    )
  }
}
