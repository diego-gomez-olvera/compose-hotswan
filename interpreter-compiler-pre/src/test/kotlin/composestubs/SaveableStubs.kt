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
package androidx.compose.runtime.saveable

import androidx.compose.runtime.MutableState

interface Saver<T, S : Any>

private object PassThroughSaver : Saver<Any?, Any>

@Suppress("UNCHECKED_CAST")
fun <T> autoSaver(): Saver<T, Any> = PassThroughSaver as Saver<T, Any>

// #1: the general overload, `saver` and `key` both defaulted. Upstream this one is @Deprecated over the
// `key` parameter, which does not affect overload resolution.
fun <T : Any> rememberSaveable(
  vararg inputs: Any?,
  saver: Saver<T, out Any> = autoSaver(),
  key: String? = null,
  init: () -> T,
): T = init()

// #2: the shape a user actually writes (`rememberSaveable { … }`). No `saver` parameter at all; upstream it
// forwards `autoSaver()` to #1. This is the call the enum promote has to recognize.
fun <T : Any> rememberSaveable(vararg inputs: Any?, init: () -> T): T = init()

// #3: an explicit, required `saver`. The user has defined the save contract, so the promoter must leave
// this alone; substituting HotSwan's saver would restore a value they never agreed to encode.
fun <T : Any> rememberSaveable(
  vararg inputs: Any?,
  saver: Saver<T, out Any>,
  init: () -> T,
): T = init()

// #4: the overload the promoter must not pick and must not rewrite (it requires an explicit `stateSaver`,
// no default), present so the overload disambiguation is a real choice, not a trivial single-candidate
// lookup.
fun <T> rememberSaveable(
  vararg inputs: Any?,
  stateSaver: Saver<T, out Any>,
  key: String? = null,
  init: () -> MutableState<T>,
): MutableState<T> = init()
