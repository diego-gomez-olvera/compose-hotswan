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
package com.skydoves.compose.hotswan.palette

/**
 * Generates curated theme palette variants for the Palette explorer: five hand-tuned palettes.
 *
 * Each variant is a complete Material 3 ColorScheme expressed as a token map. Tokens are identified by
 * name (`primary`, `secondary`, etc.) and matched against the user's theme declarations to drive the
 * source rewrite.
 */
object PaletteVariantGenerator {

  data class Variant(
    val id: String,
    val name: String,
    val description: String,
    /** Token name (e.g. "primary") to ARGB Long literal (e.g. 0xFF6650A4). */
    val tokens: Map<String, Long>,
  )

  /** Standard Material 3 ColorScheme token names that appear in `lightColorScheme(...)` / `darkColorScheme(...)`. */
  val MATERIAL3_TOKENS: Set<String> = setOf(
    "primary", "onPrimary", "primaryContainer", "onPrimaryContainer",
    "secondary", "onSecondary", "secondaryContainer", "onSecondaryContainer",
    "tertiary", "onTertiary", "tertiaryContainer", "onTertiaryContainer",
    "error", "onError", "errorContainer", "onErrorContainer",
    "background", "onBackground",
    "surface", "onSurface", "surfaceVariant", "onSurfaceVariant", "surfaceTint",
    "inverseSurface", "inverseOnSurface", "inversePrimary",
    "outline", "outlineVariant", "scrim",
  )

  fun generate(): List<Variant> = listOf(
    softPastel(),
    boldVibrant(),
    warmEarthy(),
    coolMono(),
    highContrast(),
  )

  private fun softPastel() = Variant(
    id = "soft-pastel",
    name = "Soft Pastel",
    description = "Calming pastels. Warm rose primary on cream surface.",
    tokens = mapOf(
      "primary" to 0xFFE89AAE,
      "onPrimary" to 0xFF5C2438,
      "primaryContainer" to 0xFFFFD9E2,
      "onPrimaryContainer" to 0xFF3E0F1F,
      "secondary" to 0xFFA0C4D6,
      "onSecondary" to 0xFF1F3947,
      "secondaryContainer" to 0xFFD7ECF5,
      "onSecondaryContainer" to 0xFF132630,
      "tertiary" to 0xFFCAB6D9,
      "onTertiary" to 0xFF382B45,
      "tertiaryContainer" to 0xFFE8DBF5,
      "onTertiaryContainer" to 0xFF22152F,
      "error" to 0xFFE07B7B,
      "onError" to 0xFFFFFFFF,
      "errorContainer" to 0xFFFFE0E0,
      "onErrorContainer" to 0xFF410E0B,
      "background" to 0xFFFFF8F4,
      "onBackground" to 0xFF211B1D,
      "surface" to 0xFFFFF8F4,
      "onSurface" to 0xFF211B1D,
      "surfaceVariant" to 0xFFF2DBE2,
      "onSurfaceVariant" to 0xFF514247,
      "outline" to 0xFF837377,
    ),
  )

  private fun boldVibrant() = Variant(
    id = "bold-vibrant",
    name = "Bold Vibrant",
    description = "Saturated colors. Electric primary on near-black surface.",
    tokens = mapOf(
      "primary" to 0xFF8B5CF6,
      "onPrimary" to 0xFFFFFFFF,
      "primaryContainer" to 0xFF6D28D9,
      "onPrimaryContainer" to 0xFFEDE9FE,
      "secondary" to 0xFF10B981,
      "onSecondary" to 0xFF000000,
      "secondaryContainer" to 0xFF064E3B,
      "onSecondaryContainer" to 0xFFD1FAE5,
      "tertiary" to 0xFFF59E0B,
      "onTertiary" to 0xFF000000,
      "tertiaryContainer" to 0xFF78350F,
      "onTertiaryContainer" to 0xFFFEF3C7,
      "error" to 0xFFEF4444,
      "onError" to 0xFFFFFFFF,
      "errorContainer" to 0xFF991B1B,
      "onErrorContainer" to 0xFFFEE2E2,
      "background" to 0xFF0F0F1A,
      "onBackground" to 0xFFEDEDFF,
      "surface" to 0xFF1A1A2E,
      "onSurface" to 0xFFEDEDFF,
      "surfaceVariant" to 0xFF2A2A3E,
      "onSurfaceVariant" to 0xFFC7C7D9,
      "outline" to 0xFF6B7280,
    ),
  )

  private fun warmEarthy() = Variant(
    id = "warm-earthy",
    name = "Warm Earthy",
    description = "Terracotta and olive. Grounded, organic feel.",
    tokens = mapOf(
      "primary" to 0xFFB85C38,
      "onPrimary" to 0xFFFFFFFF,
      "primaryContainer" to 0xFFFFDBC9,
      "onPrimaryContainer" to 0xFF3B1700,
      "secondary" to 0xFF8B7355,
      "onSecondary" to 0xFFFFFFFF,
      "secondaryContainer" to 0xFFEBD9C2,
      "onSecondaryContainer" to 0xFF2D1F0F,
      "tertiary" to 0xFF6B7B47,
      "onTertiary" to 0xFFFFFFFF,
      "tertiaryContainer" to 0xFFD8E4B8,
      "onTertiaryContainer" to 0xFF1F2A0A,
      "error" to 0xFF9C2A1F,
      "onError" to 0xFFFFFFFF,
      "errorContainer" to 0xFFFFDAD4,
      "onErrorContainer" to 0xFF410001,
      "background" to 0xFFFAF3E7,
      "onBackground" to 0xFF1F1A14,
      "surface" to 0xFFFAF3E7,
      "onSurface" to 0xFF1F1A14,
      "surfaceVariant" to 0xFFEDDFCB,
      "onSurfaceVariant" to 0xFF504438,
      "outline" to 0xFF827566,
    ),
  )

  private fun coolMono() = Variant(
    id = "cool-mono",
    name = "Cool Mono",
    description = "Crisp blue-grey monochrome. Professional and minimal.",
    tokens = mapOf(
      "primary" to 0xFF1E40AF,
      "onPrimary" to 0xFFFFFFFF,
      "primaryContainer" to 0xFFDBEAFE,
      "onPrimaryContainer" to 0xFF0C1F4D,
      "secondary" to 0xFF475569,
      "onSecondary" to 0xFFFFFFFF,
      "secondaryContainer" to 0xFFE2E8F0,
      "onSecondaryContainer" to 0xFF1E293B,
      "tertiary" to 0xFF64748B,
      "onTertiary" to 0xFFFFFFFF,
      "tertiaryContainer" to 0xFFF1F5F9,
      "onTertiaryContainer" to 0xFF1E293B,
      "error" to 0xFFB91C1C,
      "onError" to 0xFFFFFFFF,
      "errorContainer" to 0xFFFEE2E2,
      "onErrorContainer" to 0xFF7F1D1D,
      "background" to 0xFFF8FAFC,
      "onBackground" to 0xFF0F172A,
      "surface" to 0xFFFFFFFF,
      "onSurface" to 0xFF0F172A,
      "surfaceVariant" to 0xFFE2E8F0,
      "onSurfaceVariant" to 0xFF475569,
      "outline" to 0xFF94A3B8,
    ),
  )

  private fun highContrast() = Variant(
    id = "high-contrast",
    name = "High Contrast",
    description = "Maximum legibility. Pure black text on bright surfaces.",
    tokens = mapOf(
      "primary" to 0xFF000000,
      "onPrimary" to 0xFFFFFFFF,
      "primaryContainer" to 0xFF333333,
      "onPrimaryContainer" to 0xFFFFFFFF,
      "secondary" to 0xFFD32F2F,
      "onSecondary" to 0xFFFFFFFF,
      "secondaryContainer" to 0xFFFFCDD2,
      "onSecondaryContainer" to 0xFF410E0B,
      "tertiary" to 0xFFFFC107,
      "onTertiary" to 0xFF000000,
      "tertiaryContainer" to 0xFFFFF59D,
      "onTertiaryContainer" to 0xFF3E2C00,
      "error" to 0xFFD32F2F,
      "onError" to 0xFFFFFFFF,
      "errorContainer" to 0xFFFFCDD2,
      "onErrorContainer" to 0xFF410E0B,
      "background" to 0xFFFFFFFF,
      "onBackground" to 0xFF000000,
      "surface" to 0xFFFFFFFF,
      "onSurface" to 0xFF000000,
      "surfaceVariant" to 0xFFEEEEEE,
      "onSurfaceVariant" to 0xFF000000,
      "outline" to 0xFF000000,
    ),
  )
}
