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
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.snapshots.SnapshotStateMap
import kotlinx.serialization.KSerializer
import kotlin.reflect.KClass

// The entry point the ComposeEntryRootWrapper swaps a single-content `ComposeUIViewController { }` to
// (resolved via `referenceFunctions(CallableId("com.skydoves.compose.hotswan.ios",
// "hotSwanComposeUIViewController"))`). Signature mirrors the real `hotswan-ios` `HotSwanEntry.kt`: a single
// `content: @Composable () -> Unit` parameter, identical to `ComposeUIViewController`'s content parameter,
// so the swap transplants the content lambda verbatim and the promoted IR compiles. Returns `Any` (the real
// one returns a Kotlin/Native `UIViewController`).
fun hotSwanComposeUIViewController(content: @Composable () -> Unit): Any = TODO()

// The `configure`-carrying overload: the swap target for `ComposeUIViewController(configure = { }) { }`.
// Parameter shape mirrors the ComposeUIViewController configure-form stub (configure: () -> Unit, content)
// so the wrapper's positional arg copy is type-compatible. The real `hotswan-ios` uses
// `ComposeUIViewControllerConfiguration.() -> Unit`; the JVM test stub uses `() -> Unit` for both sides.
fun hotSwanComposeUIViewController(configure: () -> Unit, content: @Composable () -> Unit): Any = TODO()

// The warm-restart container host the wrapper injects around the swapped entry (resolved via
// `referenceFunctions(CallableId("com.skydoves.compose.hotswan.ios", "hotSwanHostInReloadContainer"))`,
// keyed by `Regular`-parameter count). Signature mirrors the real `hotswan-ios` `HotSwanAutoContainer.kt`:
// the entry's view controller plus the compiler-derived entry facade. `Any` stands in for the Kotlin/Native
// `UIViewController` the real one takes and returns, which is also what the `hotSwanComposeUIViewController`
// stubs above return, so the injected nesting type-checks.
//
// Both overloads are stubbed on purpose. The 3-argument one also carries the entry function's name, so the
// container does not have to guess the reload selector; the 2-argument one has to stay resolvable as the
// graceful degrade for a consumer on an older `hotswan-ios` (version skew is a real shipping case).
fun hotSwanHostInReloadContainer(entryViewController: Any, entryFacade: String): Any = TODO()

fun hotSwanHostInReloadContainer(
  entryViewController: Any,
  entryFacade: String,
  entryFunction: String,
): Any = TODO()

// The entry-body throw containment handler the wrapper injects as the `catch` arm of the app's entry
// (resolved via `referenceFunctions(CallableId("com.skydoves.compose.hotswan.ios",
// "hotSwanContainEntryBodyThrow"))`, matched on exactly one `Regular` parameter). Signature mirrors the real
// `hotswan-ios` `HotSwanEntryThrowContainment.kt` public overload: one `Throwable` in, the entry's
// view-controller type out. `Any` stands in for the Kotlin/Native `UIViewController`, matching the two stubs
// above; the wrapper only installs the wrap when the entry's return type is exactly this function's, so the
// stub's `Any` is what makes the `Any`-returning test entries eligible.
fun hotSwanContainEntryBodyThrow(t: Throwable): Any = TODO()

// The snapshot savers with element-type witness parameters. Signatures mirror the real `hotswan-ios`
// `HotSwanSnapshotSavers.kt`: one `KClass<*>` per element/key/value type, which the promoter materialises as
// an `IrClassReference` (`Int::class`) so the saver can reject a payload whose element types changed between
// reloads (the container cast `as List<*>` checks only the shape). No defaults: the pass emits an explicit
// argument for every witness.
fun <T> hotswanSnapshotStateListSaver(elementType: KClass<*>): Saver<SnapshotStateList<T>, Any> = TODO()

fun <K, V> hotswanSnapshotStateMapSaver(
  keyType: KClass<*>,
  valueType: KClass<*>,
): Saver<SnapshotStateMap<K, V>, Any> = TODO()

// The `@Serializable` savers the promoter injects (resolved via
// `referenceFunctions(CallableId("com.skydoves.compose.hotswan.ios", "hotswanSerializableSaver"/"…StateSaver"))`).
// Signatures mirror the real `hotswan-ios` `HotSwanSerializableSavers.kt`: a `KSerializer<T>` parameter
// and a `Saver<T, Any>` / `Saver<MutableState<T>, Any>` return that must drop into `rememberSaveable`'s
// `saver: Saver<T, out Any>` slot in the promoted IR (so the in-process test's bytecode compiles).
fun <T> hotswanSerializableSaver(serializer: KSerializer<T>): Saver<T, Any> = TODO()

fun <T> hotswanSerializableStateSaver(serializer: KSerializer<T>): Saver<MutableState<T>, Any> = TODO()

// The `enum` savers the promoter injects (resolved via
// `referenceFunctions(CallableId("com.skydoves.compose.hotswan.ios", "hotswanEnumSaver"/"…StateSaver"))`). Signatures
// mirror the real `hotswan-ios` `HotSwanEnumSavers.kt`: an `Array<E>` parameter (fed the enum's
// synthetic `E.values()` the promoter resolves in IR) and a `Saver<E, Any>` / `Saver<MutableState<E>, Any>`
// return that must drop into `rememberSaveable`'s `saver: Saver<T, out Any>` slot in the promoted IR.
fun <E : Enum<E>> hotswanEnumSaver(values: Array<E>): Saver<E, Any> = TODO()

fun <E : Enum<E>> hotswanEnumStateSaver(values: Array<E>): Saver<MutableState<E>, Any> = TODO()

// The `Set<enum>` savers the promoter injects (resolved via
// `referenceFunctions(CallableId("com.skydoves.compose.hotswan.ios", "hotswanEnumSetSaver"/"…StateSaver"))`). Signatures
// mirror the real `hotswan-ios` `HotSwanEnumSavers.kt`: an `Array<E>` parameter (fed the enum's synthetic
// `E.values()` the promoter resolves in IR) and a `Saver<Set<E>, Any>` / `Saver<MutableState<Set<E>>, Any>`
// return that must drop into `rememberSaveable`'s `saver: Saver<T, out Any>` slot in the promoted IR.
fun <E : Enum<E>> hotswanEnumSetSaver(values: Array<E>): Saver<Set<E>, Any> = TODO()

fun <E : Enum<E>> hotswanEnumSetStateSaver(values: Array<E>): Saver<MutableState<Set<E>>, Any> = TODO()

// The saved-state key of every call the promoter writes (the real one is `hotswan-ios` `HotSwanStateKey.kt`,
// a `@ReadOnlyComposable`): the call's ordinal in its function and its type fingerprint.
fun hotswanStateKey(ordinal: Int, fp: Int): String = TODO()
