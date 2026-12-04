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
@file:Suppress("ktlint:standard:filename") // descriptive stub filename (holds the collect extension)

package androidx.lifecycle.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.flow.StateFlow
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

@Composable
fun <T> StateFlow<T>.collectAsStateWithLifecycle(
  lifecycleOwner: LifecycleOwner = LifecycleOwner(),
  minActiveState: Lifecycle.State = Lifecycle.State.STARTED,
  context: CoroutineContext = EmptyCoroutineContext,
): State<T> {
  val flow = this
  return object : State<T> {
    override val value: T get() = flow.value
  }
}

// The cold-Flow arg-carrying overload, mirroring the real lifecycle-runtime-compose declaration:
//   `@Composable fun <T> Flow<T>.collectAsStateWithLifecycle(initialValue: T, lifecycleOwner = …,
//    minActiveState = …, context = …): State<T>`
// Same fq name, same declared param order, `initialValue: T` a bare fn type parameter (token `?0`), so the
// golden id string is byte-identical to the real-world contract int.
@Composable
fun <T> kotlinx.coroutines.flow.Flow<T>.collectAsStateWithLifecycle(
  initialValue: T,
  lifecycleOwner: LifecycleOwner = LifecycleOwner(),
  minActiveState: Lifecycle.State = Lifecycle.State.STARTED,
  context: CoroutineContext = EmptyCoroutineContext,
): State<T> {
  return object : State<T> {
    override val value: T get() = initialValue
  }
}

// The second real Flow-receiver overload, `lifecycle: Lifecycle` required (no default), mirroring
//   `@Composable fun <T> Flow<T>.collectAsStateWithLifecycle(initialValue: T, lifecycle: Lifecycle,
//    minActiveState = …, context = …): State<T>`
// The overload-collision control: its id string is byte-identical to the defaulted sibling's
// (`…(kotlinx.coroutines.flow.Flow,?0)`), so the producer's trailing-declared-type check (and the
// registrar's spec check) is the only thing keeping a call site of this overload from emitting or claiming
// the shared id. Present in the stubs so overload resolution at the fixtures sees the real topology.
@Composable
fun <T> kotlinx.coroutines.flow.Flow<T>.collectAsStateWithLifecycle(
  initialValue: T,
  lifecycle: Lifecycle,
  minActiveState: Lifecycle.State = Lifecycle.State.STARTED,
  context: CoroutineContext = EmptyCoroutineContext,
): State<T> {
  return object : State<T> {
    override val value: T get() = initialValue
  }
}
