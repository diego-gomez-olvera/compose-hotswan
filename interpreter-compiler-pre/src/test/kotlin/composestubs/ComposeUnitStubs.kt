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
package androidx.compose.ui.unit

@JvmInline
value class Dp(val value: Float)

val Int.dp: Dp get() = Dp(this.toFloat())

val Float.dp: Dp get() = Dp(this)

// The `Double` receiver overload real androidx declares alongside the `Int`/`Float` ones. It is what an
// unsuffixed decimal source literal binds to (`1.5.dp` is a `Double`, not a `Float`), and androidx's own
// body narrows with `this.toFloat()`, which is why the producer may narrow identically.
val Double.dp: Dp get() = Dp(this.toFloat())

@JvmInline
value class TextUnit(val packedValue: Long)

val Int.sp: TextUnit get() = TextUnit(this.toLong())

val Float.sp: TextUnit get() = TextUnit(this.toRawBits().toLong())

// `0.4.sp`: see the `Double.dp` note above.
val Double.sp: TextUnit get() = TextUnit(this.toFloat().toRawBits().toLong())
