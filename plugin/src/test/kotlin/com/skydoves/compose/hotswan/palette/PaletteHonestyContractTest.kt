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

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source-level pins against Palette's auto mode reporting success over a no-op. Each is a seam that
 * unit tests on the code cannot guard, because the failure mode is code that is never called or a
 * parameter that is never read.
 *
 *  1. **Success over a no-op.** A gate on `applied < patches.size`, where `applied` comes from
 *     `Interpreter.applyLiteralPatch` (a blind `putAll` returning `typedValues.size`), is false by
 *     construction.
 *  2. **A literal shape that is never wrapped.** Keys naming top-level `val X = Color(0x…)`
 *     declarations: `LiteralWrapTransformer` wraps constants only inside a `@Composable` body, and a
 *     file-scope initializer bakes into a `static final` field in `<clinit>` regardless, which is exactly
 *     why `LiteralDiffAnalyzer` refuses the shape and falls back to a full reload.
 *  3. **Keys anchored on `Color(`** rather than on the constant token the compiler stamps.
 *  4. **Dropped MCP parameters.** `/api/palette/explore` must forward its `exchange` like every other
 *     palette endpoint.
 *
 * Items 1–3 are pinned by absence: Palette must not push literal patches at all, because no correct
 * literal key exists for the shape it targets. Item 4 is pinned by tracing the wire.
 */
class PaletteHonestyContractTest {

  private fun repoRoot(): File {
    var d = File(System.getProperty("user.dir"))
    while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) {
      d = d.parentFile
    }
    check(File(d, "settings.gradle.kts").isFile) { "could not locate the repo root from ${System.getProperty("user.dir")}" }
    return d
  }

  private fun paletteSources(): List<File> =
    File(repoRoot(), "plugin/src/main/kotlin/com/skydoves/compose/hotswan/palette")
      .listFiles { f: File -> f.isFile && f.extension == "kt" }!!.sortedBy { it.name }

  private fun bridgeSource(): String =
    File(repoRoot(), "plugin/src/main/kotlin/com/skydoves/compose/hotswan/bridge/HttpBridgeServer.kt").readText()

  /** The body of a `private fun <name>(` … up to the next top-level `private fun `. */
  private fun functionBody(source: String, name: String): String {
    val start = source.indexOf("private fun $name(")
    assertTrue("$name not found", start >= 0)
    val next = source.indexOf("\n  private fun ", start + 1)
    return source.substring(start, if (next < 0) source.length else next)
  }

  // ── items 1-3: the literal fast path must not come back for `<clinit>`-baked declarations ────

  @Test fun `no palette source pushes a literal patch`() {
    // Not "pushes it correctly": pushes it at all. There is no correct literal key for a top-level
    // `val`, so a corrected offset would be item 2 in a new costume.
    for (file in paletteSources()) {
      val text = file.readText()
      // Strip KDoc/comments: the KDoc explains the removed mechanism at length on purpose.
      val code = text.lines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") || it.trimStart().startsWith("/*") }
      for (forbidden in listOf("runLiteralPatch", "literalPatchKey", "HotReloadService")) {
        assertFalse(
          "${file.name} must not reach for '$forbidden' — Palette rewrites source instead",
          code.any { it.contains(forbidden) },
        )
      }
    }
  }

  @Test fun `the theme detector exposes source spans, not patch keys`() {
    val fields = PaletteThemeDetector.ColorLiteral::class.java.declaredFields.map { it.name }.toSet()
    assertTrue("a rewrite needs an exact span", fields.containsAll(listOf("callStart", "callEnd", "absolutePath")))
    // A key as a computed `val ... get()` has no backing field, so check the accessor too.
    val members = fields + PaletteThemeDetector.ColorLiteral::class.java.declaredMethods.map { it.name }
    assertFalse("a literal-patch key must not be reachable from a declaration", "getLiteralPatchKey" in members)
    assertFalse("a literal-patch key must not be reachable from a declaration", "literalPatchKey" in members)
  }

  @Test fun `every palette variant is a colour scheme over known Material 3 tokens`() {
    val variants = PaletteVariantGenerator.generate()
    assertTrue(variants.isNotEmpty())
    for (variant in variants) {
      for ((token, argb) in variant.tokens) {
        assertTrue(
          "${variant.id} names '$token', which is not a ColorScheme parameter, so no theme file can map it",
          token in PaletteVariantGenerator.MATERIAL3_TOKENS,
        )
        assertEquals("${variant.id}.$token must be an opaque 0xAARRGGBB value", 0xFFL, (argb ushr 24) and 0xFFL)
      }
    }
  }

  @Test fun `the five variants are five DIFFERENT variants`() {
    // "Five variants" is itself a claim. Two palettes with the same tokens would produce two
    // identical screenshots as surely as a no-op push did.
    val variants = PaletteVariantGenerator.generate()
    assertEquals(variants.size, variants.map { it.id }.distinct().size)
    assertEquals(variants.size, variants.map { it.tokens }.distinct().size)
    for (variant in variants) {
      assertTrue("${variant.id} must set the primary token", variant.tokens.containsKey("primary"))
    }
  }

  @Test fun `five colour variants are not five axes`() {
    // Five variants on one axis must not be described as five axes. The code's own answer must stay
    // unambiguous: one implemented axis, five declared.
    assertEquals("color", PaletteRequestRules.IMPLEMENTED_AXIS)
    assertEquals(listOf("color", "spacing", "radius", "typography", "density"), PaletteRequestRules.DECLARED_AXES)
    assertEquals(
      "exactly one of the declared axes is implemented",
      1,
      PaletteRequestRules.DECLARED_AXES.count { it == PaletteRequestRules.IMPLEMENTED_AXIS },
    )
  }

  // ── item 4: the MCP parameters reach a reader ────────────────────────────────────────────────

  @Test fun `the explore endpoint forwards its exchange, like every other palette endpoint`() {
    val registration = bridgeSource().lines().first { it.contains("""createContext("/api/palette/explore")""") }
    assertTrue(
      "the explore endpoint must forward `exchange`, or the request body is unreadable: $registration",
      registration.contains("handlePaletteExplore(exchange)"),
    )
  }

  @Test fun `no palette endpoint drops its exchange while its handler wants one`() {
    val source = bridgeSource()
    for (line in source.lines().filter { it.contains("""createContext("/api/palette/""") }) {
      val handler = Regex("""handlePalette(\w+)""").find(line)?.groupValues?.get(1) ?: continue
      val takesExchange = source.contains("private fun handlePalette$handler(exchange: HttpExchange")
      if (takesExchange) {
        assertTrue(
          "handlePalette$handler takes an HttpExchange but the registration does not pass one: $line",
          line.contains("handlePalette$handler(exchange)"),
        )
      }
    }
  }

  @Test fun `every parameter BridgeClient sends to explore is read by the handler`() {
    // The end-to-end pin. `BridgeClient.explorePalette` is the only writer of this payload; if a
    // parameter is added there and not read here, it is silently dropped.
    val client = File(repoRoot(), "mcp-server/src/main/kotlin/com/skydoves/compose/hotswan/mcp/BridgeClient.kt")
    org.junit.Assume.assumeTrue("mcp-server sources not present", client.isFile)
    val clientText = client.readText()
    val start = clientText.indexOf("fun explorePalette(")
    assertTrue("BridgeClient.explorePalette not found", start >= 0)
    val end = clientText.indexOf("""post("/api/palette/explore"""", start)
    assertTrue("explorePalette must post to /api/palette/explore", end > start)

    val sentKeys = Regex(""""([a-zA-Z][a-zA-Z0-9]*)"\s*:""")
      .findAll(clientText.substring(start, end))
      .map { it.groupValues[1] }
      .toSet()
    assertTrue("expected the documented parameters, found $sentKeys", sentKeys.contains("axes"))

    val handler = functionBody(bridgeSource(), "handlePaletteExplore")
    for (key in sentKeys) {
      // It must be read out of the request body. Merely mentioning the name is not reading it:
      // `variantCount` also appears in the response object, which is how the parameter could be
      // dropped while the name stayed in the file.
      assertTrue(
        "'$key' is sent by BridgeClient but never parsed out of the request body by handlePaletteExplore",
        handler.contains("""(body, "$key")"""),
      )
    }
  }

  @Test fun `the handler builds a request whose every field the rules decide on`() {
    val handler = functionBody(bridgeSource(), "handlePaletteExplore")
    // `variantCountMalformed` is derived, not carried on the wire: it means "the caller sent
    // `variantCount` and it was not a bare integer". Demanding it be parsed by its own name would be a
    // defect, not a pin: it would let a client assert its own malformed-ness, and a client that lied
    // would turn a rejection into a silent "explore everything". It gets its own assertion below.
    val derived = setOf("variantCountMalformed")
    val declared = PaletteExploreRequest::class.java.declaredFields
      .map { it.name }
      .filterNot { it.startsWith("$") }
    for (field in declared - derived) {
      assertTrue(
        "'$field' is a wire parameter and must be parsed out of the request body",
        Regex("""$field\s*=\s*parseJson\w+\(body, "$field"\)""").containsMatchIn(handler),
      )
    }
    // …and nothing may be left to a default. A field that stops being assigned here silently reverts to
    // its declared default, which is exactly how a parameter gets dropped.
    for (field in declared) {
      assertTrue(
        "'$field' must be assigned explicitly when the handler builds the request",
        Regex("""$field\s*=""").containsMatchIn(handler),
      )
    }
    assertTrue(
      "'variantCountMalformed' must be DERIVED from the body, never read from it",
      Regex("""variantCountMalformed\s*=\s*[\w.\s]*malformedVariantCount\(""").containsMatchIn(handler),
    )
    assertFalse(
      "…and it must not be parsed as a wire field",
      handler.contains("""(body, "variantCountMalformed")"""),
    )
    assertTrue("a refusal must be distinguishable from a crash", handler.contains("PaletteRefusal"))
    assertTrue("parameter notes must reach the caller", handler.contains("""putArray("notes""""))
  }

  @Test fun `the MCP tool's axis enum is exactly the set the rules decide on`() {
    // Drift here re-opens the defect from the other end: an axis the schema offers but the rules
    // have never heard of would be refused as "unknown" rather than as "not implemented".
    val explorer = File(repoRoot(), "mcp-server/src/main/kotlin/com/skydoves/compose/hotswan/mcp/PaletteExplorer.kt")
    org.junit.Assume.assumeTrue("mcp-server sources not present", explorer.isFile)
    val declared = Regex("""supportedAxes\s*=\s*listOf\(([^)]*)\)""").find(explorer.readText())
    assertNotNull("supportedAxes not found in PaletteExplorer", declared)
    val names = Regex(""""([a-zA-Z]+)"""").findAll(declared!!.groupValues[1]).map { it.groupValues[1] }.toList()
    assertEquals(PaletteRequestRules.DECLARED_AXES, names)
  }

  // ── the verdict must survive to the caller ───────────────────────────────────────────────────

  @Test fun `the explore response carries the per-variant screen verdict`() {
    val source = bridgeSource()
    val rows = functionBody(source, "paletteSnapshotsJson")
    // The key must actually be put, not merely named: a verdict computed and then not serialized is
    // the same silence as never computing it.
    assertTrue("""each variant must report whether the screen changed""", rows.contains("""put("screenChanged""""))
    assertTrue("""and say so in words""", rows.contains("""put("verdict""""))
    val explore = functionBody(source, "handlePaletteExplore")
    assertTrue(
      "the caller must be told how many variants were PROVEN",
      explore.contains("""put("confirmedCount""""),
    )
  }
}
