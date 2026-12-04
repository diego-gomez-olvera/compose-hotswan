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

/**
 * The saved-state key that typed state gives a user `rememberSaveable` (`hotswanStateKey` in the
 * Android runtime, wired by `RememberSaveableTypedStateTransformer`): the hash of the enclosing group,
 * the state's slot (the hash of the local it initializes) and a fingerprint of its type, behind a
 * prefix no default key has (default keys are base-36 hashes).
 *
 * A scoped group replace carries a registry across only when it holds a key of this shape
 * ([SaveableRegistryInjector.snapshotAndInject] with [isTyped]). Such a key names the state and its
 * type, so a value reaches that state or nowhere. A registry without one belongs to an app without
 * typed state (desktop, or the feature switched off), whose keys are positional: carrying it could
 * hand each state its neighbour's value after a state is inserted above, and crash on the mismatched
 * types. A typed registry is carried whole, because user states also live inside library ones (a
 * `LazyColumn` saves item states inside its own default-keyed `SaveableStateHolder`). Key handling
 * can be logged with `debug.hotswan.typedKeyLog`.
 */
@InternalHotSwanApi
public object TypedStateKey {
  private const val PREFIX = "hs:"

  public fun of(groupHash: Int, slot: Int, fp: Int): String =
    PREFIX + groupHash.toString(36) + ":" + slot.toString(36) + ":" + fp.toString(36)

  public fun isTyped(key: String): Boolean = key.startsWith(PREFIX)
}
