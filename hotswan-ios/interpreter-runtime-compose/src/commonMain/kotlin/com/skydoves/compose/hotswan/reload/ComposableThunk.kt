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
package com.skydoves.compose.hotswan.reload

/**
 * Opt-in marker for a compiled `@Composable` EXIT target. [ComposableThunkInjector] collects every annotated
 * composable, assigns it a [hotswanFunKey] id and emits an `if (id == <key>) <Composable>(args[i] as T, ..., c, 0)`
 * branch into [HotSwanComposableThunks.invokeComposable], so an interpreted body can reach it by id through
 * [OP_INVOKE_COMPOSABLE] with the composer threaded. Binary retention lets the IR pass see it without runtime
 * reflection.
 *
 * Apps annotate their own EXIT targets; the compiler-filled bridge lives in the module that owns its thunks.
 */
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FUNCTION)
annotation class ComposableThunk
