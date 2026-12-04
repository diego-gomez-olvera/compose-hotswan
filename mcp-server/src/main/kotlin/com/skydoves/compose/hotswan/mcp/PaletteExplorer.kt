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
package com.skydoves.compose.hotswan.mcp

import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * MCP tool surface for HotSwan Palette: AI-driven design system iteration.
 *
 * It wraps the literal-patching path in a workflow:
 * 1. `hotswan_explore_palette`: generate N visual variants on the color axis, each applied as a safe
 *    literal patch and captured as a snapshot. The other four axis names in [supportedAxes] (spacing /
 *    radius / typography / density) are declared for forward compatibility only; nothing implements them
 *    and the plugin rejects them by name.
 * 2. `hotswan_apply_palette_variant`: permanently rewrite source to match the chosen variant.
 * 3. `hotswan_palette_status`: current session state.
 */
object PaletteExplorer {

  private val emptySchema = ToolSchema()
  private val emptyArgs = buildJsonObject {}

  private val supportedAxes = listOf("color", "spacing", "radius", "typography", "density")

  fun register(server: Server, client: BridgeClient) {
    server.addTool(
      Tool(
        name = "hotswan_explore_palette",
        inputSchema = ToolSchema(
          properties = buildJsonObject {
            put(
              "axes",
              buildJsonObject {
                put("type", "array")
                put(
                  "items",
                  buildJsonObject {
                    put("type", "string")
                    put(
                      "enum",
                      buildJsonArray { supportedAxes.forEach { add(JsonPrimitive(it)) } },
                    )
                  },
                )
                put(
                  "description",
                  "Design axes to explore. Only the color axis is implemented; other names are reserved for forward compatibility. Pass [\"color\"].",
                )
              },
            )
            put(
              "variantCount",
              buildJsonObject {
                put("type", "integer")
                put("description", "How many of the curated variants to explore. Omit it to explore all of them (5 today). A value above the number that exists, or below 1, is rejected by name rather than clamped.")
              },
            )
            put(
              "scopeFile",
              buildJsonObject {
                put("type", "string")
                put(
                  "description",
                  "Optional. Absolute path to the .kt file containing the target composable. If omitted, the currently visible composable on the device is used (resolved via @FunctionKeyMeta).",
                )
              },
            )
            put(
              "scopeFunction",
              buildJsonObject {
                put("type", "string")
                put(
                  "description",
                  "Optional. Name of the @Composable function to scope variant generation to. Required if scopeFile is provided.",
                )
              },
            )
          },
          required = listOf("axes"),
        ),
        description = """
AUTO MODE for palette exploration. Plugin internally runs the full iteration loop:
generates up to 5 curated Material 3 COLOUR palettes (all of them unless you pass
`variantCount`), applies each via literal-patch override, captures a screenshot per
variant, restores baseline. Returns a webUrl to a comparison grid the user opens in
their browser.

WHEN TO USE:
- An ANDROID device is attached via adb. Auto mode proves each variant by comparing the
  device screen, so it is refused by name on a Compose Desktop or iOS-simulator target,
  which have no adb screen — use `hotswan_show_palette_grid` there.
- The project uses a standard Material 3 theme: a Kotlin file containing
  `lightColorScheme(...)` or `darkColorScheme(...)` plus `val SomeName = Color(0xRRGGBBAA)`
  declarations whose names appear as named arguments to the scheme call.
- Plugin auto-detects the theme file (typical paths: `ui/theme/Color.kt`, `theme/Theme.kt`).
- The target files have no unsaved editor buffers.

WHEN TO FALL BACK:
- If this tool returns `{"error":"No Material 3 theme file detected"}` or
  `"no Color tokens could be mapped"`, the project does not match the auto-detection
  pattern (common for custom theme data classes, XML `colorResource(R.color.X)` themes,
  or KMP shared theme libraries). In that case run the iteration loop yourself and
  finish with `hotswan_show_palette_grid` — see that tool's description for the workflow.
- Refusals arrive as `{"error":…,"refused":true}`, meaning Palette declined and told you
  why — distinct from the plugin failing.

NOTES:
- The `axes` parameter accepts color/spacing/radius/typography/density names for
  forward compatibility, but ONLY the color axis is implemented — the other four are
  rejected by name, not silently ignored, and no spacing/radius/typography/density
  variation exists anywhere in the product. Pass `["color"]`.
- `scopeFunction` is accepted and then IGNORED (the reply says so in `notes`): Palette
  rewrites the theme's colour declarations file-wide and has no per-@Composable scope,
  so every composable reading those tokens changes.
- After the user picks a variant on the web grid and clicks Apply, the plugin
  rewrites the theme file's `Color(0x...)` literals via the IDE Document API
  (atomic, undoable). You do NOT need to call `hotswan_apply_palette_variant`
  separately — Apply on the web grid commits.
        """.trimIndent(),
      ),
    ) { request ->
      handleExplorePalette(client, request.arguments ?: emptyArgs)
    }

    server.addTool(
      Tool(
        name = "hotswan_show_palette_grid",
        inputSchema = ToolSchema(
          properties = buildJsonObject {
            put(
              "variants",
              buildJsonObject {
                put("type", "array")
                put(
                  "description",
                  "Array of variant entries. Each entry is an object with name, description, screenshotPath (absolute), and optional id.",
                )
                put(
                  "items",
                  buildJsonObject {
                    put("type", "object")
                    put(
                      "properties",
                      buildJsonObject {
                        put("id", buildJsonObject { put("type", "string") })
                        put("name", buildJsonObject { put("type", "string") })
                        put("description", buildJsonObject { put("type", "string") })
                        put("screenshotPath", buildJsonObject { put("type", "string") })
                        put(
                          "swatches",
                          buildJsonObject {
                            put("type", "array")
                            put(
                              "description",
                              "Optional. Up to 4 hex color strings (e.g. \"#0288D1\") representing the variant's palette. Shown as labeled swatches under the screenshot in the grid UI.",
                            )
                            put("items", buildJsonObject { put("type", "string") })
                          },
                        )
                        put(
                          "edits",
                          buildJsonObject {
                            put("type", "array")
                            put(
                              "description",
                              "Source-text edits to apply when this variant is picked. Plugin saves the file and the existing HotSwan file watcher drives the hot-reload pipeline so the device updates. Provide for live click-preview and Apply.",
                            )
                            put(
                              "items",
                              buildJsonObject {
                                put("type", "object")
                                put(
                                  "properties",
                                  buildJsonObject {
                                    put(
                                      "file",
                                      buildJsonObject {
                                        put("type", "string")
                                        put("description", "Absolute path to the .kt file to edit.")
                                      },
                                    )
                                    put(
                                      "find",
                                      buildJsonObject {
                                        put("type", "string")
                                        put("description", "Original substring to replace (must be unique enough within the file).")
                                      },
                                    )
                                    put(
                                      "replace",
                                      buildJsonObject {
                                        put("type", "string")
                                        put("description", "New substring to write in place of `find`.")
                                      },
                                    )
                                  },
                                )
                                put(
                                  "required",
                                  buildJsonArray {
                                    add(JsonPrimitive("file"))
                                    add(JsonPrimitive("find"))
                                    add(JsonPrimitive("replace"))
                                  },
                                )
                              },
                            )
                          },
                        )
                      },
                    )
                    put(
                      "required",
                      buildJsonArray {
                        add(JsonPrimitive("name"))
                        add(JsonPrimitive("screenshotPath"))
                      },
                    )
                  },
                )
              },
            )
          },
          required = listOf("variants"),
        ),
        description = """
MANUAL MODE for palette exploration. You produce the variants yourself (you own
the iteration loop), then call this tool to display them in a comparison grid
that the user opens in a browser. When the user clicks a card, the plugin
re-applies that variant's `edits` via the IDE Document API — the existing
HotSwan file watcher then drives the hot-reload pipeline (literal-patch fast
path for Color/dp/sp edits = sub-second), so the device reflects the picked
variant 1-2 seconds after click.

WHEN TO USE:
Use this when `hotswan_explore_palette` cannot run (project does not use
standard Material 3 lightColorScheme/darkColorScheme with Kotlin Color()
literals). Examples: custom theme data class, XML `colorResource(R.color.X)`,
KMP shared theme library, projects that intentionally avoid M3.

REQUIRED ITERATION LOOP (do all this BEFORE calling this tool):

1. Identify the screen file the user is currently viewing (the Composable that
   should change). Typically you can derive it from `hotswan_get_hierarchy` or
   from context.

2. Capture a baseline screenshot via `hotswan_take_screenshot`. Remember its
   `screenshotPath`.

3. For EACH variant you want to create (recommended 3-5):
   a. Use your file edit tool to replace specific literals in the screen file:
      `Color(0xRRGGBBAA)`, `N.dp`, `N.sp`, `RoundedCornerShape(N.dp)`, etc.
      Keep a record of each find/replace pair you make.
   b. Call `hotswan_reload({files: ["<absolute path>"]})` to trigger hot reload.
      For literal-only edits this uses the fast path and completes in <1s.
   c. Wait 1-2 seconds (e.g. via your sleep/delay primitive) for the device to
      finish rendering.
   d. Call `hotswan_take_screenshot()` and remember its `screenshotPath`.
   e. Revert all the edits you made in step (a) so the next variant starts
      from baseline. (You can use `hotswan_revert_change` for this, or your
      own undo tracking.)

4. Call THIS tool with one entry per variant:
   - `name`: short label (e.g. "Ocean Breeze")
   - `description`: 1-line summary of what changed
   - `screenshotPath`: the absolute path captured in step 3(d)
   - `edits`: array of `{file, find, replace}` entries — REQUIRED for click-to-apply.
     Use the EXACT same find/replace pairs from step 3(a). Without this the
     grid is static and the user's pick won't reach the device.
   - `swatches`: optional array of up to 4 hex strings for the colored swatch
     row beneath each thumbnail (e.g. `["#E8F4FA","#D9ECF5","#0288D1","#4FC3F7"]`).

5. Tell the user the returned `webUrl` so they open it in a browser. The grid
   shows all variants side by side. The user clicks any thumbnail to live-apply
   that variant on device; the plugin tracks the picked variantId in
   decision-history (queryable via `hotswan_get_decision_history`).

EDITS FORMAT NOTE:
- `find` must be a substring of the current file content; the plugin does a
  string find-and-replace via the IDE Document API. Make `find` specific
  enough to be unique (include surrounding context if a literal like "8.dp"
  could appear multiple times).
- The plugin captures baseline file contents on session start and restores
  them on Reset / browser close, so the user always returns to the original
  state if they don't click Apply.
        """.trimIndent(),
      ),
    ) { request ->
      handleShowGrid(client, request.arguments ?: emptyArgs)
    }

    server.addTool(
      Tool(
        name = "hotswan_apply_palette_variant",
        inputSchema = ToolSchema(
          properties = buildJsonObject {
            put(
              "variantId",
              buildJsonObject {
                put("type", "string")
                put(
                  "description",
                  "ID returned by hotswan_explore_palette (e.g. \"color-warm-2\"). Permanently rewrites the source literals to match this variant and records the choice in decision history.",
                )
              },
            )
            put(
              "reason",
              buildJsonObject {
                put("type", "string")
                put("description", "Human-readable rationale for the choice. Stored in decision history.")
              },
            )
          },
          required = listOf("variantId"),
        ),
        description = "Permanently write a variant's colours into the source. The id may come from either hotswan_explore_palette or hotswan_show_palette_grid — both register their variants in the same session. The plugin replaces the targeted literals through the IDE Document API (whole-file set-text inside a write command, so it is atomic and undoable in the editor); saving the document is what makes the file watcher run a fresh hot reload, so the HotSwan watcher must already be running for the device to update. Requires an ACTIVE palette session and ends it: after applying you cannot reset back to the baseline through Palette, and hotswan_palette_status will report no session. Records the decision in the existing decision history (readable with hotswan_get_decision_history).",
      ),
    ) { request ->
      handleApplyVariant(client, request.arguments ?: emptyArgs)
    }

    server.addTool(
      Tool(
        name = "hotswan_palette_status",
        inputSchema = emptySchema,
        description = "Get the current Palette session: {themeFile,variantCount,confirmedCount,startedAt,manual,snapshots[]}, where each snapshot is {variantId,name,description,screenshotPath,screenshotId,swatches} plus screenChanged/verdict once the device has been compared. `confirmedCount` is the number whose screen actually changed — the honest count, which can be lower than `variantCount`. There is NO session state beyond that: it does not report which axes were explored, whether the web grid is open, or the last applied variant. Applying a variant ENDS the session, so after hotswan_apply_palette_variant this answers {\"error\":\"No active palette session…\"} — that error means \"none open\", not \"failed\". Use it to check progress or resume after reconnecting.",
      ),
    ) { _ ->
      handlePaletteStatus(client)
    }
  }

  private fun handleExplorePalette(client: BridgeClient, args: JsonObject): CallToolResult {
    return try {
      val axes = args["axes"]?.jsonArray?.mapNotNull { it.jsonPrimitive.content }
        ?: return missingParam("axes")
      if (axes.isEmpty()) return error("axes must be a non-empty array")
      val invalid = axes.filterNot { supportedAxes.contains(it) }
      if (invalid.isNotEmpty()) {
        return error("Unsupported axes: $invalid. Allowed: $supportedAxes")
      }
      // Forwarded verbatim (JSON text, or absent when the caller omitted it) rather than parsed to an Int
      // with a default. The plugin answers absent, valid and malformed differently ("explore all",
      // honour-or-reject-by-name, and an explicit malformed refusal); defaulting or clamping here would
      // invent an argument the caller never sent or rewrite one before the plugin could refuse it.
      val variantCountRaw = args["variantCount"]?.toString()
      val scopeFile = args["scopeFile"]?.jsonPrimitive?.content
      val scopeFunction = args["scopeFunction"]?.jsonPrimitive?.content
      if (scopeFile != null && scopeFunction == null) {
        return error("scopeFunction is required when scopeFile is provided")
      }

      val response = client.explorePalette(
        axes = axes,
        variantCountRaw = variantCountRaw,
        scopeFile = scopeFile,
        scopeFunction = scopeFunction,
      )
      CallToolResult(content = listOf(TextContent(text = response)))
    } catch (e: Exception) {
      errorResultLocal(e)
    }
  }

  private fun handleShowGrid(client: BridgeClient, args: JsonObject): CallToolResult {
    return try {
      val variantsArray = args["variants"]?.jsonArray
        ?: return missingParam("variants")
      if (variantsArray.isEmpty()) return error("variants must be a non-empty array")
      val response = client.showPaletteGrid(variantsArray.toString())
      CallToolResult(content = listOf(TextContent(text = response)))
    } catch (e: Exception) {
      errorResultLocal(e)
    }
  }

  private fun handleApplyVariant(client: BridgeClient, args: JsonObject): CallToolResult {
    return try {
      val variantId = args["variantId"]?.jsonPrimitive?.content
        ?: return missingParam("variantId")
      val reason = args["reason"]?.jsonPrimitive?.content ?: ""
      val response = client.applyPaletteVariant(variantId = variantId, reason = reason)
      CallToolResult(content = listOf(TextContent(text = response)))
    } catch (e: Exception) {
      errorResultLocal(e)
    }
  }

  private fun handlePaletteStatus(client: BridgeClient): CallToolResult {
    return try {
      val response = client.getPaletteStatus()
      CallToolResult(content = listOf(TextContent(text = response)))
    } catch (e: Exception) {
      errorResultLocal(e)
    }
  }

  private fun missingParam(name: String): CallToolResult =
    CallToolResult(
      content = listOf(TextContent(text = "Missing required parameter: $name")),
      isError = true,
    )

  private fun error(message: String): CallToolResult =
    CallToolResult(
      content = listOf(TextContent(text = message)),
      isError = true,
    )

  private fun errorResultLocal(e: Exception): CallToolResult =
    CallToolResult(
      content = listOf(TextContent(text = "Error: ${e.message}")),
      isError = true,
    )
}
