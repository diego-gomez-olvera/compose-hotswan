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
package com.skydoves.compose.hotswan.reload

/**
 * A decoded value-class const placeholder in the [OpStream.consts] pool; the Kotlin/Native counterpart of
 * the JVM `Messages.SerializedConst.ValueClassConst`. This transport module has no compose.ui, so it cannot
 * build a real `androidx.compose.ui.graphics.Color`; the wire `0x05 VALUE_CLASS` const decodes to this plain
 * `(kind, bits)` carrier instead, and the shipping `hotswan-ios` runtime hydrates it (for example to
 * `Color(bits)`) after `install`.
 *
 * [kind] selects the value-class family (1=Color, 2=Dp, 3=Sp; the same vocabulary as the producer's `VC_*`
 * constants and the JVM codec's `TAG_VALUE_CLASS` payload). [bits] carries the underlying literal (for a
 * Color, the source ARGB `Long`).
 */
data class RawValueClassConst(val kind: Int, val bits: Long)
