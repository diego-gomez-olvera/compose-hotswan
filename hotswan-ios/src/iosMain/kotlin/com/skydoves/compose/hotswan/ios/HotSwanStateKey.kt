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
package com.skydoves.compose.hotswan.ios

import androidx.compose.runtime.Composable
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.currentComposer

/**
 * The saved-state key of a state that the `RememberSaveablePromoter` IR pass promoted.
 *
 * Combines the caller's composite key hash, the call's [ordinal] among the calls the pass keyed in
 * its function, and the type fingerprint [fp]. Without the type part, an edit that changed a
 * state's type at the same position would be handed the old value on a restore (a delta revert, a
 * warm restart, navigating back) and fail with a `ClassCastException`; with it, the restore finds
 * no entry and runs `init`. The saved value itself keeps its plain form.
 *
 * `@ReadOnlyComposable`, so it has no group of its own and reads the hash of the caller's group,
 * the one `rememberSaveable` itself keys by, whether the compiled body or the interpreter calls it.
 */
@Composable
@ReadOnlyComposable
@OptIn(InternalComposeApi::class)
public fun hotswanStateKey(ordinal: Int, fp: Int): String =
    currentComposer.compositeKeyHashCode.toString(36) + ":" + ordinal + ":" + fp.toString(36)
