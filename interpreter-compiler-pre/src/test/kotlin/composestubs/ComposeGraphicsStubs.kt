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
@file:Suppress("ktlint:standard:filename") // descriptive stub filename (holds Color + its factory functions)

package androidx.compose.ui.graphics

@JvmInline
value class Color(val value: ULong)

fun Color(color: Long): Color = Color(color.toULong())

fun Color(color: Int): Color = Color((color.toLong() and 0xFFFFFFFFL).toULong())

// A cross-module top-level `val` (compiled here, referenced from a fixture via the classpath, i.e. a
// dependency `val`, not recompiled with its user). The val fold must not fold this on the JVM leg: a JVM
// `.class` carries no non-const-`val` initializer, so `stableValInitializer` finds none and declines, so a
// value-only edit to a dependency `val` can never go silently stale via a folded, un-recompiled consumer.
val ExternalAccent: Color = Color(0xFF445566)

// The real `Shape` marker shape: the stability annotation lives on the base interface (the
// `RoundedCornerShape` concrete class in real compose-foundation is unannotated and inherits the contract),
// exercising the transitive supertype walk of the auto-factory admission.
@androidx.compose.runtime.Stable
interface Shape
