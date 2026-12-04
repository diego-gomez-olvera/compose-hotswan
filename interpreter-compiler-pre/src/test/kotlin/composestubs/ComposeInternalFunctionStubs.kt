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
package androidx.compose.runtime.internal

/** `@Composable () -> Unit` under K2: arity 0, plain content, the only content shape the runtime bridge carries. */
fun interface ComposableFunction0<out R> {
  fun invoke(): R
}

/**
 * `@Composable (P1) -> R`, and the receiver-scoped `@Composable P1.() -> R` (K2 counts the receiver in the
 * arity), i.e. the `BoxScope.() -> Unit` scoped-content shape.
 */
fun interface ComposableFunction1<in P1, out R> {
  fun invoke(p1: P1): R
}

/** `@Composable (P1, P2) -> R`: pins the arity parse (N=2 → `kotlin.Function4`) beyond the 0/1 cases. */
fun interface ComposableFunction2<in P1, in P2, out R> {
  fun invoke(p1: P1, p2: P2): R
}
