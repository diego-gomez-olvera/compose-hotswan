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
package androidx.compose.runtime

import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.snapshots.SnapshotStateMap

// `@Target` mirrors the real `androidx.compose.runtime.Composable` (which includes `TYPE`) so it can be
// applied to a function type (`@Composable () -> Unit`), the shape the ComposeEntryRootWrapper stubs
// (`ComposeUIViewController` / `hotSwanComposeUIViewController` content parameter) need. The real
// annotation carries no runtime cost off the JVM Compose plugin; this is inert here (no Compose plugin).
@Retention(AnnotationRetention.BINARY)
@Target(
  AnnotationTarget.FUNCTION,
  AnnotationTarget.TYPE,
  AnnotationTarget.TYPE_PARAMETER,
  AnnotationTarget.PROPERTY_GETTER,
)
annotation class Composable

// `State` + the `getValue`/`setValue` delegate operators mirror the real compose-runtime SnapshotState.kt
// shape: `val s by flow.collectAsStateWithLifecycle()` resolves `getValue` to this extension (declared
// extension-receiver class `androidx.compose.runtime.State`), which is what the producer's delegated-local
// matcher pins the `State.value` getter id from.
interface State<out T> {
  val value: T
}

interface MutableState<T> : State<T> {
  override var value: T
}

operator fun <T> State<T>.getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>): T = value

operator fun <T> MutableState<T>.setValue(
  thisRef: Any?,
  property: kotlin.reflect.KProperty<*>,
  value: T,
) {
  this.value = value
}

private class MutableStateStub<T>(override var value: T) : MutableState<T>

fun <T> mutableStateOf(value: T): MutableState<T> = MutableStateStub(value)

// `mutableStateListOf` / `mutableStateMapOf` mirror the real compose-runtime signatures: their declared
// return type is the concrete `SnapshotStateList`/`SnapshotStateMap` (see SnapshotStubs.kt), which is what
// the promoter's [snapshotCollectionKind] matches on `remember`'s type.
fun <T> mutableStateListOf(): SnapshotStateList<T> = SnapshotStateList()

fun <T> mutableStateListOf(vararg elements: T): SnapshotStateList<T> = SnapshotStateList()

fun <K, V> mutableStateMapOf(): SnapshotStateMap<K, V> = SnapshotStateMap()

fun <K, V> mutableStateMapOf(vararg pairs: Pair<K, V>): SnapshotStateMap<K, V> = SnapshotStateMap()

fun <T> remember(calculation: () -> T): T = calculation()

fun <T> remember(key1: Any?, calculation: () -> T): T = calculation()

fun <T> remember(key1: Any?, key2: Any?, calculation: () -> T): T = calculation()

fun <T> remember(key1: Any?, key2: Any?, key3: Any?, calculation: () -> T): T = calculation()

fun <T> remember(vararg keys: Any?, calculation: () -> T): T = calculation()

/**
 * The `key(vararg keys, block)` intrinsic. The `block` param is declared with the K2 special function-kind
 * stand-in [androidx.compose.runtime.internal.ComposableFunction0] (not an annotated `kotlin.Function0`) so a
 * fixture call resolves the same `classFqName` the Compose FIR plugin emits, which is what the producer's
 * `isComposableFunctionType` / `composableFunctionArity` recognition keys on. Real `key` is
 * `@Composable inline fun <T> key(vararg keys: Any?, block: @Composable () -> T): T`.
 */
fun <T> key(
  vararg keys: Any?,
  block: androidx.compose.runtime.internal.ComposableFunction0<T>,
): T = block.invoke()
