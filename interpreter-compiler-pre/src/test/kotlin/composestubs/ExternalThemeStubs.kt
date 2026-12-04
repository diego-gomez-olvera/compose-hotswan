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
@file:Suppress("ktlint:standard:filename") // descriptive stub filename (holds the cross-module theme shape)

package com.skydoves.compose.hotswan.extstubs

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.staticCompositionLocalOf

class ExtStyle(val label: String)

class ExtColors(val primary: ExtStyle, val accent: ExtStyle)

class ExtTypography(val h1: ExtStyle)

val ExternalLocalColors: ProvidableCompositionLocal<ExtColors> =
  staticCompositionLocalOf { ExtColors(ExtStyle("ext"), ExtStyle("accent")) }

val ExternalLocalTypography: ProvidableCompositionLocal<ExtTypography> =
  staticCompositionLocalOf { ExtTypography(ExtStyle("h1")) }

object ExternalTheme {
  val colors: ExtColors
    @Composable get() = ExternalLocalColors.current

  val typography: ExtTypography
    @Composable get() = ExternalLocalTypography.current
}

/**
 * A top-level cross-module `@Composable val`.
 *
 * Both halves gate the top-level branch on the property's parent being an `IrPackageFragment`
 * (`isInStableSingletonContainer` / `property.parent !is IrPackageFragment`). On K2 the JVM backend moves a
 * classpath top-level property under its file-facade class only in a lowering after the IR extensions, so the
 * extension sees the package fragment, as a Kotlin/Native klib has on the iOS leg (the only leg that emits
 * op-streams), and both halves admit it. Real apps do register top-level composable-getter exits.
 */
val externalAccent: ExtStyle
  @Composable get() = ExternalLocalColors.current.accent

/** Negative: the same accessor on a plain `class`, whose receiver is not a discarded-safe singleton. */
class ExternalNotASingletonTheme {
  val colors: ExtColors
    @Composable get() = ExternalLocalColors.current
}

/** Negative: an extension `@Composable val`; an extension receiver is not the zero-arg op-14 contract. */
val String.externalThemedColors: ExtColors
  @Composable get() = ExternalLocalColors.current
