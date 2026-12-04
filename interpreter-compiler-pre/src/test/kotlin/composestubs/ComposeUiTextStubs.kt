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
@file:Suppress("ktlint:standard:filename")

package androidx.compose.ui.text

import androidx.compose.runtime.Immutable

/**
 * `AnnotatedString`'s shape for the constructor omitted-default path: `@Immutable`, one required param, and a
 * trailing run of defaulted ones.
 *
 * It lives in `composestubs/` rather than in the fixture string on purpose. The fixture string is compiled as a
 * fresh module, while this file is already a compiled `.class` on that compile's classpath, so a host calling
 * `AnnotatedString("hi")` answers what a module-local class cannot: whether a deserialized defaulted param still
 * reports `hasDefaultValue()` at the pre-lowering vantage. If it did not, the path would reach nothing outside the
 * module being compiled.
 *
 * This covers the JVM `.class` leg, the harsher of the two: the iOS leg reads a klib, where FIR2IR materializes a
 * stub `IrExpressionBody` for a deserialized defaulted param. It says nothing about the klib leg itself.
 */
@Immutable
class AnnotatedString(
  val text: String,
  val spanStyles: List<String> = emptyList(),
  val paragraphStyles: List<String> = emptyList(),
)
