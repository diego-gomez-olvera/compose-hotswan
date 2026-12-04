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
 * The parameters `hotswan_explore_palette` sends, and the rule that decides what Palette may do with them.
 *
 * A caller must never be told its request was carried out when it was not, so every parameter has exactly
 * one of three fates, and "quietly ignored" is not among them:
 *  - honoured: `variantCount` slices the generated list; `scopeFile` pins the file whose colour
 *    declarations are rewritten.
 *  - rejected by name: an axis Palette does not implement, or a `variantCount` it cannot satisfy, fails
 *    the call with a reason naming the value. Palette varies only the colour axis;
 *    `spacing`/`radius`/`typography`/`density` exist in the MCP schema's enum for forward compatibility.
 *  - acknowledged as ignored: `scopeFunction` cannot be honoured (Palette rewrites colour declarations
 *    file-wide), but the MCP schema requires it with `scopeFile`, so failing it would make `scopeFile`
 *    unusable. It is reported back in `notes`.
 */
data class PaletteExploreRequest(
  val axes: List<String>,
  val variantCount: Int?,
  val scopeFile: String?,
  val scopeFunction: String?,
  /** True when `variantCount` was sent but could not be read as an integer; see [malformedVariantCount]. */
  val variantCountMalformed: Boolean = false,
)

/** The outcome of applying [PaletteRequestRules] to a [PaletteExploreRequest]. */
internal sealed interface PaletteRequestVerdict {
  /** The request is runnable. [variantCount] is resolved and [notes] must reach the caller. */
  data class Accepted(
    val variantCount: Int,
    val scopeFile: String?,
    val notes: List<String>,
  ) : PaletteRequestVerdict

  /** The request names something Palette does not do. [reason] is user-facing and names the value. */
  data class Rejected(val reason: String) : PaletteRequestVerdict
}

/**
 * `variantCount` was present in the request but was not a bare integer.
 *
 * `parseJsonInt` returns null for `"3"` and `3.5` alike, which would read as "omitted", and omitted means
 * explore everything. A malformed value must not silently become a larger request.
 */
internal fun malformedVariantCount(body: String, parsed: Int?): Boolean =
  parsed == null && Regex(""""variantCount"\s*:""").containsMatchIn(body)

internal object PaletteRequestRules {

  /** The one axis Palette actually varies. */
  const val IMPLEMENTED_AXIS: String = "color"

  /**
   * Axis names the MCP tool schema's `enum` accepts. Only [IMPLEMENTED_AXIS] is implemented;
   * the rest are declared for forward compatibility and are rejected by name, not ignored.
   */
  val DECLARED_AXES: List<String> = listOf("color", "spacing", "radius", "typography", "density")

  fun validate(request: PaletteExploreRequest, availableVariants: Int): PaletteRequestVerdict {
    val axes = request.axes.map { it.trim() }.filter { it.isNotEmpty() }
    if (axes.isEmpty()) {
      return PaletteRequestVerdict.Rejected(
        "'axes' is required and must name at least one axis. HotSwan Palette implements the " +
          "'$IMPLEMENTED_AXIS' axis only — re-run with axes=[\"$IMPLEMENTED_AXIS\"].",
      )
    }

    val unknown = axes.filter { it !in DECLARED_AXES }.distinct()
    if (unknown.isNotEmpty()) {
      return PaletteRequestVerdict.Rejected(
        "unknown axis ${unknown.joinToString(", ") { "'$it'" }}. Accepted names are " +
          DECLARED_AXES.joinToString(", ") { "'$it'" } +
          ", of which HotSwan Palette implements '$IMPLEMENTED_AXIS' only.",
      )
    }

    val unimplemented = axes.filter { it != IMPLEMENTED_AXIS }.distinct()
    if (unimplemented.isNotEmpty()) {
      return PaletteRequestVerdict.Rejected(
        "axis ${unimplemented.joinToString(", ") { "'$it'" }} is declared in the tool schema but is " +
          "NOT implemented: HotSwan Palette varies the '$IMPLEMENTED_AXIS' axis only. It generates " +
          "curated Material 3 colour schemes and rewrites the theme's Color(0x...) declarations; it " +
          "does not vary spacing, corner radius, typography or density. Re-run with " +
          "axes=[\"$IMPLEMENTED_AXIS\"], or drive those axes yourself and publish the result with " +
          "hotswan_show_palette_grid.",
      )
    }

    if (availableVariants <= 0) {
      return PaletteRequestVerdict.Rejected("no palette variants are available to explore")
    }

    if (request.variantCountMalformed) {
      return PaletteRequestVerdict.Rejected(
        "'variantCount' was sent but is not a bare integer (a quoted \"3\" or a decimal 3.5 does not " +
          "count). Rather than treat it as absent — which means \"explore all $availableVariants\" — " +
          "send an integer between 1 and $availableVariants, or omit the field.",
      )
    }

    val requested = request.variantCount
    val resolved = when {
      requested == null -> availableVariants
      requested < 1 -> return PaletteRequestVerdict.Rejected(
        "variantCount=$requested is not a variant count — ask for between 1 and $availableVariants.",
      )
      requested > availableVariants -> return PaletteRequestVerdict.Rejected(
        "variantCount=$requested cannot be produced: HotSwan Palette ships $availableVariants curated " +
          "colour variants and does not synthesise more. Ask for at most $availableVariants, or " +
          "generate your own variants and publish them with hotswan_show_palette_grid.",
      )
      else -> requested
    }

    val notes = mutableListOf<String>()
    val scopeFunction = request.scopeFunction?.trim()?.takeIf { it.isNotEmpty() }
    if (scopeFunction != null) {
      notes.add(
        "scopeFunction='$scopeFunction' was IGNORED: Palette rewrites the theme's colour " +
          "declarations file-wide and has no per-@Composable scope. Every composable that reads " +
          "those tokens changes, not just '$scopeFunction'.",
      )
    }
    val scopeFile = request.scopeFile?.trim()?.takeIf { it.isNotEmpty() }
    if (scopeFile != null) {
      notes.add("scopeFile='$scopeFile' was honoured: only that file's colour declarations were rewritten.")
    }
    if (requested != null && requested < availableVariants) {
      notes.add("variantCount=$requested was honoured: $availableVariants variants exist, the first $requested were explored.")
    }

    return PaletteRequestVerdict.Accepted(
      variantCount = resolved,
      scopeFile = scopeFile,
      notes = notes,
    )
  }
}
