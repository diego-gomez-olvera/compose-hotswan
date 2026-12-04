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

import com.skydoves.compose.hotswan.interpreter.runtime.InterpreterContinuationBridge.CreateOrNull;
import com.skydoves.compose.hotswan.interpreter.runtime.InterpreterContinuationBridge.Dispatch;
import kotlin.Unit;
import kotlin.coroutines.Continuation;
import kotlin.coroutines.jvm.internal.RestrictedContinuationImpl;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * The {@link RestrictedContinuationImpl} counterpart of {@link InterpreterContinuationBridge}, for
 * restricted suspension ({@code sequence { }} / {@code iterator { }} bodies, i.e.
 * {@code RestrictedSuspendLambda}). Its context is {@code EmptyCoroutineContext} and it is never
 * intercepted, so it extends {@code RestrictedContinuationImpl} rather than {@code ContinuationImpl}.
 * Otherwise identical; see {@link InterpreterContinuationBridge} for the rationale.
 */
final class InterpreterRestrictedContinuationBridge extends RestrictedContinuationImpl {

  final InterpreterInstance carrier;
  private final Dispatch dispatch;
  private final CreateOrNull createOrNull;

  InterpreterRestrictedContinuationBridge(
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
    return dispatch.dispatch(carrier, InterpreterContinuationBridge.INVOKE_SUSPEND, new Object[] { result });
  }

  @NotNull
  @Override
  public Continuation<Unit> create(@NotNull Continuation<?> completion) {
    Continuation<?> fresh = createOrNull.create(carrier, InterpreterContinuationBridge.NO_VALUE, completion);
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
