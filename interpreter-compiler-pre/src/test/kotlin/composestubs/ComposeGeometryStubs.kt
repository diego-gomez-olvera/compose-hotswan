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
package androidx.compose.ui.geometry

@JvmInline
value class Offset(private val packed: Long) {
  val x: Float get() = Float.fromBits((packed shr 32).toInt())
  val y: Float get() = Float.fromBits((packed and 0xFFFFFFFFL).toInt())
}

@Suppress("FunctionName")
fun Offset(x: Float, y: Float): Offset =
  Offset((x.toRawBits().toLong() shl 32) or (y.toRawBits().toLong() and 0xFFFFFFFFL))
