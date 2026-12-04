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
package com.skydoves.compose.hotswan.interpreter.runtime;

import kotlin.Unit;
import kotlin.coroutines.Continuation;
import kotlin.coroutines.jvm.internal.ContinuationImpl;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * How a suspend continuation carrier crosses into ART when its continuation class was stripped from
 * the DEX (the body of a {@code LaunchedEffect}, {@code produceState}, {@code launch} or
 * {@code Flow.collect}), so the interpreter created it as an {@link InterpreterInstance}.
 *
 * <h3>Why not a {@link java.lang.reflect.Proxy}, and why Java</h3>
 * kotlinx's {@code Continuation.intercepted()} is
 * {@code (this as? kotlin.coroutines.jvm.internal.ContinuationImpl)?.intercepted() ?: this}. A proxy
 * over the {@code Continuation} interface is not a {@code ContinuationImpl}, so interception is
 * skipped and {@code delay()} resumes the raw proxy on kotlinx's {@code DefaultExecutor} thread; a
 * Compose effect touching the UI from there throws {@code CalledFromWrongThreadException}. As a real
 * {@link ContinuationImpl} subclass, the inherited {@code intercepted()} wraps this in the context's
 * {@code ContinuationInterceptor} and resumption lands on the right dispatcher.
 *
 * <p>{@code ContinuationImpl} and {@code RestrictedContinuationImpl} are public in bytecode but
 * {@code internal} to the Kotlin frontend, and the {@code @Suppress("INVISIBLE_MEMBER")} workaround
 * is explicitly unsupported by kotlinc. Java sees only the public bytecode, so it can subclass them
 * without suppression and stays immune to Kotlin visibility changes.
 *
 * <h3>Inherited unchanged</h3>
 * <ul>
 *   <li>{@code final intercepted()}, which routes through the {@code ContinuationInterceptor}.</li>
 *   <li>{@code final resumeWith(Object)}: {@code BaseContinuationImpl}'s resume loop calls
 *       {@link #invokeSuspend(Object)} and forwards a non-suspended outcome to
 *       {@code completion.resumeWith(…)}. The completion is itself an ART {@code Continuation}
 *       (another bridge when the parent is interpreted), so nested chains work unchanged.</li>
 *   <li>{@code getContext()}, taken from {@code completion.getContext()} in the super constructor,
 *       which is why {@code completion} must be a real {@code Continuation}, never a raw
 *       {@link InterpreterInstance}.</li>
 *   <li>{@code releaseIntercepted()}, {@code getCallerFrame()}, {@code getStackTraceElement()},
 *       {@code toString()}.</li>
 * </ul>
 *
 * <h3>Overridden</h3>
 * <ul>
 *   <li>{@link #invokeSuspend(Object)} re-enters the interpreter on the carrier's generated
 *       {@code invokeSuspend(Object)Object} body, passing the boxed {@code kotlin.Result} through
 *       unchanged (the body's prologue calls {@code ResultKt.throwOnFailure}).</li>
 *   <li>{@code create(value, completion)} / {@code create(completion)}: {@code BaseContinuationImpl}'s
 *       defaults throw {@code UnsupportedOperationException}, which would break
 *       {@code createCoroutineUnintercepted}'s {@code BaseContinuationImpl} fast path. These run the
 *       carrier's real {@code create} in the interpreter and wrap the result in another bridge.</li>
 * </ul>
 */
final class InterpreterContinuationBridge extends ContinuationImpl {

  /** {@code BaseContinuationImpl.invokeSuspend(Object)Object}, the generated state-machine entry. */
  static final String INVOKE_SUSPEND = "invokeSuspend(Ljava/lang/Object;)Ljava/lang/Object;";

  /**
   * Passed to {@link CreateOrNull} for the one-argument {@code create(completion)}, distinguishing it
   * from {@code create(value, completion)}, whose {@code value} may be null.
   */
  static final Object NO_VALUE = new Object();

  /** Re-enters the interpreter for a method on a carrier. */
  interface Dispatch {
    @Nullable Object dispatch(@NotNull InterpreterInstance carrier, @NotNull String nameAndDesc, @NotNull Object[] args);
  }

  /**
   * Runs the carrier's real {@code create} overload and wraps the new carrier in another bridge, or
   * returns {@code null} when the carrier has no matching {@code create} (the caller then uses
   * {@code BaseContinuationImpl}'s default).
   *
   * @param value the lambda receiver or value, or {@link #NO_VALUE} for the one-argument form.
   */
  interface CreateOrNull {
    @Nullable Continuation<?> create(@NotNull InterpreterInstance carrier, @Nullable Object value, @NotNull Continuation<?> completion);
  }

  final InterpreterInstance carrier;
  private final Dispatch dispatch;
  private final CreateOrNull createOrNull;

  /**
   * @param carrier the interpreter-resident continuation carrier.
   * @param completion the carrier's {@code completion}, already coerced to an ART {@code Continuation}
   *     by {@code StackInterpreter.coerceForArtBoundary} (the super constructor reads its context).
   * @param dispatch re-enters the interpreter ({@code StackInterpreter.dispatchOnInterpreterInstance}).
   * @param createOrNull runs the carrier's real {@code create} and wraps the result.
   */
  InterpreterContinuationBridge(
      @NotNull InterpreterInstance carrier,
      @NotNull Continuation<Object> completion,
      @NotNull Dispatch dispatch,
      @NotNull CreateOrNull createOrNull) {
    super(completion);
    this.carrier = carrier;
    this.dispatch = dispatch;
    this.createOrNull = createOrNull;
  }

  @Nullable
  @Override
  protected Object invokeSuspend(@Nullable Object result) {
    return dispatch.dispatch(carrier, INVOKE_SUSPEND, new Object[] { result });
  }

  @NotNull
  @Override
  public Continuation<Unit> create(@NotNull Continuation<?> completion) {
    Continuation<?> fresh = createOrNull.create(carrier, NO_VALUE, completion);
    if (fresh != null) {
      @SuppressWarnings("unchecked")
      Continuation<Unit> typed = (Continuation<Unit>) fresh;
      return typed;
    }
    return super.create(completion);
  }

  @NotNull
  @Override
  public Continuation<Unit> create(@Nullable Object value, @NotNull Continuation<?> completion) {
    Continuation<?> fresh = createOrNull.create(carrier, value, completion);
    if (fresh != null) {
      @SuppressWarnings("unchecked")
      Continuation<Unit> typed = (Continuation<Unit>) fresh;
      return typed;
    }
    return super.create(value, completion);
  }
}
