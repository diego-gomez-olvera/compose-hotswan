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
package com.skydoves.compose.hotswan.timeline

import java.io.File
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date

object TimelineHtmlExporter {

  private const val LOGO_BASE64 = "PHN2ZyB4bWxucz0iaHR0cDovL3d3dy53My5vcmcvMjAwMC9zdmciIHdpZHRoPSIyNTAiIGhlaWdodD0iMjUwIiBmaWxsPSJub25lIiB2aWV3Qm94PSIwIDAgMjUwIDI1MCI+CiAgPHBhdGggZD0ibTE3NiA4Mi45Yy04Ljc5LTEyLjgzLTQuMS0yOS42MSA3Ljc1LTM0LjU0IDQuMyA2LjYyIDkuNDMgMTAuOCAyNi4xNSAxNS4zNmwyNy4xOCAxOC41M2MyLjc5IDEuNTQgNC45NyAxLjY3IDQuNTMtMC4yNi0wLjQzLTEuOTItMTEuNjMtMTcuNTgtMTUuNTgtMjguNjVsMS44NS04LjYzYy00LjYxLTE2LjQtMTcuMDUtMjkuMzUtMzguODYtMjkuNzFoLTEuMjJjLTI1LjM1IDAtNDEuOTMgMjEuNzItNDEuOTMgNDQuOTcgMCAxMS44NCAzLjg4IDIyLjkxIDguMjggMzIuNzRsMzIuOCA3Mi4wNS01NC42OC01MS44My0xMTkuMy01MC42MiAyNC45NCA1Mi42Ni0yNi44Ni04LjA4IDM3LjM4IDQ3LjMyaC00MC4wOGw1NC40MyA3OS4wOGgxMjcuMWMyMy4zMiAwIDQ2LjgtMjEuMTcgNDYuOC00OC41MiAwLTExLjE2LTQuMjMtMjMuOTQtOS45OC0zMi42MmwtNTAuNjctNjkuMjV6IiBmaWxsPSJ1cmwoI3BhaW50MF9saW5lYXJfMTAwXzIyNSkiLz4KICA8cGF0aCBkPSJtMjI2LjEgNTMuMzQgMS44NS04LjYzYy0wLjM0LTEuMTgtMC43My0yLjM0LTEuMTctMy40OGwtNi41NCAyLjk4LTE3LjE0LTkuMDggNi4xMiAxMi42OHYxNS45MWw1LjktMTAuMzhoMTAuOTh6IiBmaWxsPSIjNzMyNjRBIi8+CiAgPHBhdGggZD0ibTIzNy4xIDgyLjI1YzIuNzkgMS41NCA0Ljk3IDEuNjcgNC41My0wLjI2LTAuNDMtMS45Mi0xMS42My0xNy41OC0xNS41OC0yOC42NWgtMTAuOThsMjQgMjkuNjUtMS45Ny0wLjc0eiIgZmlsbD0idXJsKCNwYWludDFfbGluZWFyXzEwMF8yMjUpIi8+CiAgPHBhdGggZD0ibTE3OS42IDI5LjczYy0xLjM5IDIuNS01LjkzIDkuMjUtOS42MSAxNC43NS0zLjI2IDEwLjM5LTIuOTUgMjIuNzYgNC40MSAzNi41MWw1Ny4yNyAxMjQuNiAwLjQ5LTAuODljMi45NC01Ljk4IDQuNTItMTIuNzEgNC41Mi0xOS45NSAwLTExLjE2LTQuMjQtMjMuOTQtOS45OS0zMi42MmwtNTAuNjctNjkuMjVjLTYuOTItOS44OS01LjA1LTI2LjU4IDcuNzUtMzQuNTQtNC41My02LjM0LTQuMTctMTMuMTMtNC4xNy0xOC42M3oiIGZpbGw9InVybCgjcGFpbnQyX2xpbmVhcl8xMDBfMjI1KSIvPgogIDxwYXRoIGQ9Im0xNDcuOSA3NS4wNmMyLjQtMTAuMSA2LjM3LTE5LjM0IDE4LjkyLTI4LjkxbDEyLjgxLTE2LjQyYy0xLjU5IDIuNzYtNS41NiA4LjY4LTkuNjEgMTQuNzUtMy4xMiAxMC4wMy0yLjcgMjIuNzYgNC40MSAzNi41MWw1Ny4yNyAxMjQuNi00NC43LTQwLjg1LTMyLjgtNzIuMDVjLTMuMjctNy4yNy01LjEtMTIuMjUtNi4zLTE3LjY1eiIgZmlsbD0idXJsKCNwYWludDNfbGluZWFyXzEwMF8yMjUpIi8+CiAgPHBhdGggZD0ibTguMzUgMTU0LjIgNTQuNDMgNzkuMDggNDguNS0zOC4wM2gtOC45NGMtMTIuNzEgMC0yNC4yMi01LjQ5LTMxLjYzLTE0LjJsLTIyLjI4LTI2Ljg1aC00MC4wOHoiIGZpbGw9InVybCgjcGFpbnQ0X2xpbmVhcl8xMDBfMjI1KSIvPgogIDxwYXRoIGQ9Im04LjM1IDE1NC4yIDY5LjI3IDM0LjA1LTYuOTEtNy4yLTExLjU5LTEyLjc0LTEwLjY5LTE0LjExaC00MC4wOHoiIGZpbGw9InVybCgjcGFpbnQ1X2xpbmVhcl8xMDBfMjI1KSIvPgogIDxwYXRoIGQ9Im0xMS4wNSAxMDYuOSA0OC4wNyA2MS40MyAzOC45NS0yOC44OC0xMC4wNi05LjUxLTUwLjEtMTQuOTYtMjYuODYtOC4wOHoiIGZpbGw9InVybCgjcGFpbnQ2X2xpbmVhcl8xMDBfMjI1KSIvPgogIDxwYXRoIGQ9Im0xMi45NyA2Mi4zMSA3NS4wNCA2Ny42Mi01MC4xLTE0Ljk2LTI0Ljk0LTUyLjY2eiIgZmlsbD0idXJsKCNwYWludDdfbGluZWFyXzEwMF8yMjUpIi8+CiAgPHBhdGggZD0ibTEzLjE0IDYyLjMxIDExOS4yIDUwLjYyLTAuNjcgNTguMzUtMi42My0yLjI2LTExNS45LTEwNi43eiIgZmlsbD0idXJsKCNwYWludDhfbGluZWFyXzEwMF8yMjUpIi8+CiAgPHBhdGggZD0ibTU5LjEyIDE2OC4zIDM4Ljk1LTI4Ljg4IDU5LjcyIDU1LjgyaC01NS40NWMtMTIuNzEgMC0yNC4yMi01LjQ5LTMxLjYzLTE0LjJsLTExLjU5LTEyLjc0eiIgZmlsbD0idXJsKCNwYWludDlfbGluZWFyXzEwMF8yMjUpIi8+CiAgPHBhdGggZD0ibTEzMi4zIDExMi45IDM0LjYgODIuMzNoLTkuMTJsLTI2LjE1LTIzLjk4IDAuNjctNTguMzV6IiBmaWxsPSJ1cmwoI3BhaW50MTBfbGluZWFyXzEwMF8yMjUpIi8+CiAgPHBhdGggZD0ibTE4NyAxNjQuOC00My40NSA2OC41M2g0Ni4zNWMxOC4wMiAwIDM0LjYtMTIuMzIgNDEuOC0yNy42OGwtNDQuNy00MC44NXoiIGZpbGw9InVybCgjcGFpbnQxMV9saW5lYXJfMTAwXzIyNSkiLz4KICA8cGF0aCBkPSJtNjIuNzggMjMzLjMgNDguNS0zOC4wM2g1NS42M2wtMjMuMzcgMzguMDNoLTgwLjc2eiIgZmlsbD0idXJsKCNwYWludDEyX2xpbmVhcl8xMDBfMjI1KSIvPgogIDxkZWZzPgogICAgPGxpbmVhckdyYWRpZW50IGlkPSJwYWludDBfbGluZWFyXzEwMF8yMjUiIHgxPSIxMjUiIHgyPSIxMjUiIHkxPSIxNSIgeTI9IjIzMy4zIiBncmFkaWVudFVuaXRzPSJ1c2VyU3BhY2VPblVzZSI+CiAgICAgIDxzdG9wIHN0b3AtY29sb3I9IiNGNjkwNEEiIG9mZnNldD0iMCIvPgogICAgICA8c3RvcCBzdG9wLWNvbG9yPSIjRjc5QTUzIiBvZmZzZXQ9IjEiLz4KICAgIDwvbGluZWFyR3JhZGllbnQ+CiAgICA8bGluZWFyR3JhZGllbnQgaWQ9InBhaW50MV9saW5lYXJfMTAwXzIyNSIgeDE9IjIyOC41IiB4Mj0iMjI4LjUiIHkxPSI1My4zNCIgeTI9IjgzLjQzIiBncmFkaWVudFVuaXRzPSJ1c2VyU3BhY2VPblVzZSI+CiAgICAgIDxzdG9wIHN0b3AtY29sb3I9IiNGMTYxMzEiIG9mZnNldD0iMCIvPgogICAgICA8c3RvcCBzdG9wLWNvbG9yPSIjRjA1OTJCIiBvZmZzZXQ9IjEiLz4KICAgIDwvbGluZWFyR3JhZGllbnQ+CiAgICA8bGluZWFyR3JhZGllbnQgaWQ9InBhaW50Ml9saW5lYXJfMTAwXzIyNSIgeDE9IjE5OS41IiB4Mj0iMTk5LjUiIHkxPSIyOS43MyIgeTI9IjIwNS42IiBncmFkaWVudFVuaXRzPSJ1c2VyU3BhY2VPblVzZSI+CiAgICAgIDxzdG9wIHN0b3AtY29sb3I9IiNGNzkyOUMiIG9mZnNldD0iMCIvPgogICAgICA8c3RvcCBzdG9wLWNvbG9yPSIjRjA3MjlBIiBvZmZzZXQ9IjEiLz4KICAgIDwvbGluZWFyR3JhZGllbnQ+CiAgICA8bGluZWFyR3JhZGllbnQgaWQ9InBhaW50M19saW5lYXJfMTAwXzIyNSIgeDE9IjE4OS44IiB4Mj0iMTg5LjgiIHkxPSIyOS43MyIgeTI9IjIwNS42IiBncmFkaWVudFVuaXRzPSJ1c2VyU3BhY2VPblVzZSI+CiAgICAgIDxzdG9wIHN0b3AtY29sb3I9IiNFQzVBOEYiIG9mZnNldD0iMCIvPgogICAgICA8c3RvcCBzdG9wLWNvbG9yPSIjRjA3MjlBIiBvZmZzZXQ9IjEiLz4KICAgIDwvbGluZWFyR3JhZGllbnQ+CiAgICA8bGluZWFyR3JhZGllbnQgaWQ9InBhaW50NF9saW5lYXJfMTAwXzIyNSIgeDE9IjU5LjgxIiB4Mj0iNTkuODEiIHkxPSIxNTQuMiIgeTI9IjIzMy4zIiBncmFkaWVudFVuaXRzPSJ1c2VyU3BhY2VPblVzZSI+CiAgICAgIDxzdG9wIHN0b3AtY29sb3I9IiNGMTVEMkEiIG9mZnNldD0iMCIvPgogICAgICA8c3RvcCBzdG9wLWNvbG9yPSIjRjA1NjJCIiBvZmZzZXQ9IjEiLz4KICAgIDwvbGluZWFyR3JhZGllbnQ+CiAgICA8bGluZWFyR3JhZGllbnQgaWQ9InBhaW50NV9saW5lYXJfMTAwXzIyNSIgeDE9IjQyLjk5IiB4Mj0iNDIuOTkiIHkxPSIxNTQuMiIgeTI9IjE4OC4zIiBncmFkaWVudFVuaXRzPSJ1c2VyU3BhY2VPblVzZSI+CiAgICAgIDxzdG9wIHN0b3AtY29sb3I9IiNGNzlBNTEiIG9mZnNldD0iMCIvPgogICAgICA8c3RvcCBzdG9wLWNvbG9yPSIjRjc5NzUyIiBvZmZzZXQ9IjEiLz4KICAgIDwvbGluZWFyR3JhZGllbnQ+CiAgICA8bGluZWFyR3JhZGllbnQgaWQ9InBhaW50Nl9saW5lYXJfMTAwXzIyNSIgeDE9IjU0LjU2IiB4Mj0iNTQuNTYiIHkxPSIxMDYuOSIgeTI9IjE2OC4zIiBncmFkaWVudFVuaXRzPSJ1c2VyU3BhY2VPblVzZSI+CiAgICAgIDxzdG9wIHN0b3AtY29sb3I9IiNGMDcyOUEiIG9mZnNldD0iMCIvPgogICAgICA8c3RvcCBzdG9wLWNvbG9yPSIjRjM3Qzk4IiBvZmZzZXQ9IjEiLz4KICAgIDwvbGluZWFyR3JhZGllbnQ+CiAgICA8bGluZWFyR3JhZGllbnQgaWQ9InBhaW50N19saW5lYXJfMTAwXzIyNSIgeDE9IjUwLjQ5IiB4Mj0iNTAuNDkiIHkxPSI2Mi4zMSIgeTI9IjEyOS45IiBncmFkaWVudFVuaXRzPSJ1c2VyU3BhY2VPblVzZSI+CiAgICAgIDxzdG9wIHN0b3AtY29sb3I9IiNGMDU0MkIiIG9mZnNldD0iMCIvPgogICAgICA8c3RvcCBzdG9wLWNvbG9yPSIjRTg0ODI4IiBvZmZzZXQ9IjEiLz4KICAgIDwvbGluZWFyR3JhZGllbnQ+CiAgICA8bGluZWFyR3JhZGllbnQgaWQ9InBhaW50OF9saW5lYXJfMTAwXzIyNSIgeDE9IjcyLjcyIiB4Mj0iNzIuNzIiIHkxPSI2Mi4zMSIgeTI9IjE2OSIgZ3JhZGllbnRVbml0cz0idXNlclNwYWNlT25Vc2UiPgogICAgICA8c3RvcCBzdG9wLWNvbG9yPSIjRjY4QjQ4IiBvZmZzZXQ9IjAiLz4KICAgICAgPHN0b3Agc3RvcC1jb2xvcj0iI0Y3OTI1MSIgb2Zmc2V0PSIxIi8+CiAgICA8L2xpbmVhckdyYWRpZW50PgogICAgPGxpbmVhckdyYWRpZW50IGlkPSJwYWludDlfbGluZWFyXzEwMF8yMjUiIHgxPSIxMDguNSIgeDI9IjEwOC41IiB5MT0iMTM5LjQiIHkyPSIxOTUuMyIgZ3JhZGllbnRVbml0cz0idXNlclNwYWNlT25Vc2UiPgogICAgICA8c3RvcCBzdG9wLWNvbG9yPSIjRTgzRTc0IiBvZmZzZXQ9IjAiLz4KICAgICAgPHN0b3Agc3RvcC1jb2xvcj0iI0U4M0U3NiIgb2Zmc2V0PSIxIi8+CiAgICA8L2xpbmVhckdyYWRpZW50PgogICAgPGxpbmVhckdyYWRpZW50IGlkPSJwYWludDEwX2xpbmVhcl8xMDBfMjI1IiB4MT0iMTQ0LjgiIHgyPSIxNDQuOCIgeTE9IjExMi45IiB5Mj0iMTk1LjMiIGdyYWRpZW50VW5pdHM9InVzZXJTcGFjZU9uVXNlIj4KICAgICAgPHN0b3Agc3RvcC1jb2xvcj0iI0YxNjAzNCIgb2Zmc2V0PSIwIi8+CiAgICAgIDxzdG9wIHN0b3AtY29sb3I9IiNGMDU4MkMiIG9mZnNldD0iMSIvPgogICAgPC9saW5lYXJHcmFkaWVudD4KICAgIDxsaW5lYXJHcmFkaWVudCBpZD0icGFpbnQxMV9saW5lYXJfMTAwXzIyNSIgeDE9IjE4Ny42IiB4Mj0iMTg3LjYiIHkxPSIxNjQuOCIgeTI9IjIzMy4zIiBncmFkaWVudFVuaXRzPSJ1c2VyU3BhY2VPblVzZSI+CiAgICAgIDxzdG9wIHN0b3AtY29sb3I9IiNFODM1NzIiIG9mZnNldD0iMCIvPgogICAgICA8c3RvcCBzdG9wLWNvbG9yPSIjRTgzRTc2IiBvZmZzZXQ9IjEiLz4KICAgIDwvbGluZWFyR3JhZGllbnQ+CiAgICA8bGluZWFyR3JhZGllbnQgaWQ9InBhaW50MTJfbGluZWFyXzEwMF8yMjUiIHgxPSIxMTQuOCIgeDI9IjExNC44IiB5MT0iMTk1LjMiIHkyPSIyMzMuMyIgZ3JhZGllbnRVbml0cz0idXNlclNwYWNlT25Vc2UiPgogICAgICA8c3RvcCBzdG9wLWNvbG9yPSIjRjI3NDhGIiBvZmZzZXQ9IjAiLz4KICAgICAgPHN0b3Agc3RvcC1jb2xvcj0iI0YzNzY5MSIgb2Zmc2V0PSIxIi8+CiAgICA8L2xpbmVhckdyYWRpZW50PgogIDwvZGVmcz4KPC9zdmc+"

  fun export(entries: List<SnapshotEntry>, outputFile: File): Boolean {
    return try {
      val html = buildHtml(entries)
      outputFile.writeText(html, Charsets.UTF_8)
      true
    } catch (_: Exception) {
      false
    }
  }

  private fun buildHtml(entries: List<SnapshotEntry>): String {
    val timeFormat = SimpleDateFormat("HH:mm:ss")
    val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss")
    val now = dateFormat.format(Date())
    val count = entries.size
    val plural = if (count != 1) "s" else ""

    val galleryCards = buildGalleryCards(entries, timeFormat)

    return """<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>HotSwan Snapshot Report</title>
<link rel="icon" type="image/svg+xml" href="data:image/svg+xml;base64,$LOGO_BASE64"/>
<style>
${buildCss()}
</style>
</head>
<body>

<header>
  <div class="header-logo">
    <img src="data:image/svg+xml;base64,$LOGO_BASE64" alt="HotSwan" width="40" height="40"/>
    <h1>HotSwan Snapshot Report</h1>
  </div>
  <p class="meta">Generated: $now &middot; $count snapshot$plural</p>
</header>

<section id="gallery">
  <h2>Development Snapshot</h2>
  <p class="section-desc">Scroll horizontally to see all snapshots in chronological order. Click any card to select it for comparison or overlay.</p>
  <div class="timeline-scroll-wrapper">
    <button class="scroll-arrow left" onclick="scrollTimeline(-1)" aria-label="Scroll left">&#8249;</button>
    <button class="scroll-arrow right" onclick="scrollTimeline(1)" aria-label="Scroll right">&#8250;</button>
    <div class="card-grid" id="timeline-grid">
      <div class="timeline-line"><div class="progress"></div></div>
$galleryCards
    </div>
  </div>
</section>

${buildCompareOverlaySection()}

<footer>
  <p>Generated by <a href="https://hotswan.dev/" target="_blank" rel="noopener">Compose HotSwan</a></p>
</footer>

<script>
${buildJs()}
</script>
</body>
</html>"""
  }

  private fun mimeType(entry: SnapshotEntry): String {
    return if (entry.screenshotFile.endsWith(".jpg", ignoreCase = true)) "image/jpeg" else "image/png"
  }

  private fun encodeScreenshot(entry: SnapshotEntry): String {
    val file = File(entry.screenshotFile)
    if (!file.exists()) return ""
    return try {
      val bytes = file.readBytes()
      Base64.getEncoder().encodeToString(bytes)
    } catch (_: Exception) {
      ""
    }
  }

  private fun escapeHtml(text: String): String {
    return text
      .replace("&", "&amp;")
      .replace("<", "&lt;")
      .replace(">", "&gt;")
      .replace("\"", "&quot;")
  }

  private fun buildGalleryCards(entries: List<SnapshotEntry>, timeFormat: SimpleDateFormat): String {
    val sb = StringBuilder()
    for ((index, entry) in entries.withIndex()) {
      val base64 = encodeScreenshot(entry)
      val timeStr = timeFormat.format(Date(entry.timestamp))
      val fileNames = entry.changedFiles.joinToString(", ") { it.substringAfterLast('/') }

      sb.append("    <div class=\"card\" data-index=\"$index\">\n")
      sb.append("      <div class=\"card-img-wrapper\">\n")
      if (base64.isNotEmpty()) {
        val mime = mimeType(entry)
        sb.append("        <img src=\"data:$mime;base64,$base64\" alt=\"Snapshot #${entry.id}\" loading=\"lazy\"/>\n")
      } else {
        sb.append("        <div class=\"no-image\">No image</div>\n")
      }
      sb.append("      </div>\n")
      sb.append("      <div class=\"card-info\">\n")
      sb.append("        <div class=\"card-time\">$timeStr</div>\n")
      sb.append("        <div class=\"card-files\">${escapeHtml(fileNames)}</div>\n")
      sb.append("        <div class=\"card-actions\">\n")
      sb.append("          <button class=\"copy-btn\" onclick=\"copyImage($index)\" title=\"Copy screenshot to clipboard\">Copy</button>\n")
      sb.append("          <button class=\"compare-btn\" onclick=\"loadCompare($index)\" title=\"Load into Before/After slider\">Compare</button>\n")
      sb.append("        </div>\n")
      sb.append("      </div>\n")
      sb.append("</div>\n")
    }
    return sb.toString()
  }

  private fun buildCompareOverlaySection(): String = """
<section id="overlay">
  <div class="compare-overlay-section">
    <div class="compare-overlay-header">
      <h2>Compare &amp; Overlay</h2>
    </div>
    <p class="section-desc">Select a screenshot above, then click <strong>Compare</strong> to see changes from the previous step, or drop a design file to overlay.</p>

    <div class="source-panels">
      <div>
        <div class="source-panel-header">
          <span class="step-circle">1</span> Selected Screenshot <span class="dim-label" id="screenshot-dims"></span>
          <div class="compare-mode-toggle" id="compare-mode-toggle" style="display:none;">
            <button class="active" data-mode="none">None</button>
            <button data-mode="slider">Slider</button>
            <button data-mode="overlay">Overlay</button>
          </div>
        </div>
        <!-- Static view -->
        <div class="source-preview" id="source-left">
          <img id="overlay-screenshot" style="display:none;" alt=""/>
          <div class="empty-state" id="overlay-empty">Click a screenshot card above<br/>to select it</div>
        </div>
        <!-- Comparison view (replaces static when active) -->
        <div id="compare-result" style="display:none;">
          <div id="result-slider">
            <div class="slider-wrap" id="slider-wrap">
              <div class="slider-after"><img id="after-img" alt="After"/></div>
              <div class="slider-before" id="slider-before"><img id="before-img" alt="Before"/></div>
              <div class="slider-divider" id="slider-divider" style="left:50%"><div class="handle">&#8596;</div></div>
              <input type="range" id="slider-range" min="0" max="100" value="50"/>
            </div>
          </div>
          <div id="result-overlay" style="display:none;">
            <div class="overlay-wrap" id="overlay-wrap">
              <img id="overlay-base" class="base-layer" alt=""/>
              <img id="overlay-top" class="top-layer" alt=""/>
            </div>
          </div>
        </div>
        <div class="compare-controls" id="compare-controls" style="display:none;">
          <label id="opacity-control" style="display:none;">Opacity: <input type="range" id="overlay-opacity" min="0" max="100" value="50"/></label>
          <button onclick="clearCompare()">Clear</button>
        </div>
      </div>
      <div>
        <div class="source-panel-header">
          <span class="step-circle">2</span> Compare With
          <div class="source-tabs" id="source-tabs">
            <button class="active" data-tab="prev">Previous Step</button>
            <button data-tab="design">Design File</button>
          </div>
        </div>
        <div id="tab-prev">
          <div class="source-preview" id="source-right-prev">
            <div class="empty-state" id="prev-empty">Click <strong>Compare</strong> on any card<br/>to load the previous step</div>
            <img id="prev-step-img" style="display:none;" alt=""/>
          </div>
        </div>
        <div id="tab-design" style="display:none;">
          <div class="overlay-drop-zone" id="drop-zone">
            <div class="drop-icon">&#128444;</div>
            <div class="drop-text">Drop your design file here</div>
            <div class="drop-subtext">PNG, JPG, or Figma export &middot; Click to browse</div>
          </div>
        </div>
        <div class="resize-controls" id="resize-controls" style="display:none;">
          <label>W: <input type="number" id="resize-w" min="1" class="resize-input"/></label>
          <label>H: <input type="number" id="resize-h" min="1" class="resize-input"/></label>
          <label class="ratio-label"><input type="checkbox" id="lock-ratio" checked/> Keep ratio</label>
          <button class="fit-btn" onclick="fitToScreenshot()" title="Fit design to screenshot size">Fit</button>
        </div>
      </div>
    </div>
  </div>
</section>"""

  private fun buildCss(): String = """
*, *::before, *::after { box-sizing: border-box; margin: 0; padding: 0; }

:root {
  --bg: #ffffff; --fg: #1a1a1a; --card-bg: #f8f8f8; --card-border: #e0e0e0;
  --accent: #4080ff; --accent-light: #e8f0ff; --header-bg: #f0f4ff;
  --shadow: rgba(0,0,0,0.08); --hint: #888; --timeline-line: #d0d8e8;
}
@media (prefers-color-scheme: dark) {
  :root {
    --bg: #1e1e1e; --fg: #e0e0e0; --card-bg: #2a2a2a; --card-border: #444;
    --accent: #5090ff; --accent-light: #2a3a50; --header-bg: #252a35;
    --shadow: rgba(0,0,0,0.3); --hint: #888; --timeline-line: #3a4050;
  }
}

body { font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif; background: var(--bg); color: var(--fg); line-height: 1.5; padding: 0 20px 40px; max-width: 1400px; margin: 0 auto; }
header { text-align: center; padding: 32px 0 16px; border-bottom: 1px solid var(--card-border); margin-bottom: 24px; }
.header-logo { display: flex; align-items: center; justify-content: center; gap: 10px; }
.header-logo img { flex-shrink: 0; }
header h1 { font-size: 1.5em; font-weight: 700; }
header .meta { color: var(--hint); font-size: 0.85em; margin-top: 4px; }
h2 { font-size: 1.15em; margin-bottom: 12px; padding-bottom: 6px; border-bottom: 2px solid var(--accent); display: inline-block; }
section { margin-bottom: 40px; }
.section-desc { color: var(--hint); font-size: 0.85em; margin-bottom: 16px; }
footer { text-align: center; color: var(--hint); font-size: 0.8em; border-top: 1px solid var(--card-border); padding-top: 16px; }
footer a { color: var(--accent); text-decoration: none; font-weight: 600; }
footer a:hover { text-decoration: underline; }

/* Timeline Gallery */
.timeline-scroll-wrapper { position: relative; }
.timeline-scroll-wrapper .scroll-arrow {
  position: absolute; top: 50%; transform: translateY(-50%); z-index: 10;
  width: 36px; height: 36px; border-radius: 50%; background: var(--bg);
  border: 1px solid var(--card-border); color: var(--fg); font-size: 1.2em;
  cursor: pointer; display: flex; align-items: center; justify-content: center;
  box-shadow: 0 2px 8px var(--shadow); transition: background 0.15s, border-color 0.15s;
}
.timeline-scroll-wrapper .scroll-arrow:hover { background: var(--accent-light); border-color: var(--accent); }
.timeline-scroll-wrapper .scroll-arrow.left { left: -4px; }
.timeline-scroll-wrapper .scroll-arrow.right { right: -4px; }
.timeline-scroll-wrapper .scroll-arrow.hidden { opacity: 0; pointer-events: none; transition: opacity 0.2s; }

.card-grid {
  display: flex; overflow-x: auto; padding: 52px 20px 20px; gap: 20px;
  position: relative; scroll-behavior: smooth; -webkit-overflow-scrolling: touch;
  scrollbar-width: thin;
}
.card-grid::-webkit-scrollbar { height: 6px; }
.card-grid::-webkit-scrollbar-track { background: var(--card-bg); border-radius: 3px; }
.card-grid::-webkit-scrollbar-thumb { background: var(--card-border); border-radius: 3px; }

/* Timeline connecting line */
.timeline-line {
  position: absolute; top: 30px;
  height: 3px; background: var(--timeline-line); z-index: 0;
  border-radius: 2px; pointer-events: none;
}
.timeline-line .progress {
  height: 100%; background: var(--accent); border-radius: 2px;
  width: 0%; transition: width 0.4s ease;
}

.card {
  position: relative; min-width: 260px; flex: 0 0 260px;
  background: var(--card-bg); border: 2px solid var(--card-border);
  border-radius: 12px; transition: border-color 0.2s, box-shadow 0.2s, transform 0.2s;
  cursor: pointer; z-index: 1;
}
.card:hover { border-color: var(--accent); box-shadow: 0 4px 16px var(--shadow); transform: translateY(-2px); }
.card.selected { border-color: var(--accent); box-shadow: 0 0 0 3px var(--accent-light), 0 4px 16px var(--shadow); }

/* Timeline dot */
.card .timeline-dot {
  position: absolute; top: -36px; left: 50%; transform: translateX(-50%);
  width: 28px; height: 28px; border-radius: 50%;
  background: var(--card-bg); border: 3px solid var(--timeline-line);
  color: var(--hint); font-size: 0.75em; font-weight: 700;
  display: flex; align-items: center; justify-content: center;
  z-index: 2; transition: background 0.2s, border-color 0.2s, color 0.2s;
}
.card.selected .timeline-dot, .card:hover .timeline-dot {
  background: var(--accent); border-color: var(--accent); color: #fff;
}
.card .timeline-connector {
  position: absolute; top: -8px; left: 50%; transform: translateX(-50%);
  width: 2px; height: 8px; background: var(--timeline-line); z-index: 1;
}
.card.selected .timeline-connector { background: var(--accent); }

.card-img-wrapper { position: relative; background: var(--card-border); border-radius: 10px 10px 0 0; overflow: hidden; }
.card-img-wrapper img { display: block; width: 100%; height: auto; }
.no-image { display: flex; align-items: center; justify-content: center; height: 300px; color: var(--hint); font-size: 0.9em; }
.card-info { padding: 10px 12px; }
.card-time { font-weight: 600; font-size: 0.95em; }
.card-meta { color: var(--hint); font-size: 0.8em; margin-top: 2px; }
.card-files { font-size: 0.8em; color: var(--accent); margin-top: 4px; word-break: break-word; }
.card-actions { display: flex; gap: 6px; margin-top: 8px; }
.card-actions button { font-size: 0.75em; padding: 4px 10px; border: 1px solid var(--card-border); border-radius: 5px; background: var(--bg); color: var(--fg); cursor: pointer; transition: background 0.15s, border-color 0.15s; }
.card-actions button:hover { background: var(--accent-light); border-color: var(--accent); }
.card-actions button.active { background: var(--accent); color: #fff; border-color: var(--accent); }


/* Compare & Overlay unified section */
.compare-overlay-section { max-width: 1000px; margin: 0 auto; }
.compare-overlay-header { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 8px; margin-bottom: 16px; }
.compare-overlay-header h2 { margin-bottom: 0; }

/* Source panels */
.source-panels { display: grid; grid-template-columns: 1fr 1fr; gap: 20px; margin-bottom: 20px; align-items: start; }
.source-panels > div { display: flex; flex-direction: column; }
.source-panel-header { font-size: 0.85em; font-weight: 600; margin-bottom: 8px; display: flex; align-items: center; gap: 6px; flex-shrink: 0; flex-wrap: wrap; }
.dim-label { color: var(--hint); font-weight: 400; font-size: 0.85em; }
.source-panel-header .step-circle {
  width: 22px; height: 22px; border-radius: 50%; background: var(--accent);
  color: #fff; font-size: 0.7em; font-weight: 700;
  display: inline-flex; align-items: center; justify-content: center; flex-shrink: 0;
}
.source-preview {
  background: var(--card-bg); border: 1px solid var(--card-border); border-radius: 12px;
  overflow: hidden;
}
.source-preview img { display: block; width: 100%; height: auto; }
.source-preview .empty-state { color: var(--hint); font-size: 0.85em; text-align: center; padding: 60px 20px; line-height: 1.6; }

/* Tab switcher for compare source */
.source-tabs { display: flex; gap: 0; margin-left: auto; }
.source-tabs button {
  font-size: 0.75em; padding: 4px 10px; border: 1px solid var(--card-border);
  background: var(--card-bg); color: var(--hint); cursor: pointer; transition: all 0.15s;
}
.source-tabs button:first-child { border-radius: 8px 0 0 8px; }
.source-tabs button:last-child { border-radius: 0 8px 8px 0; border-left: none; }
.source-tabs button.active { background: var(--accent); color: #fff; border-color: var(--accent); }

/* Drop zone */
.overlay-drop-zone {
  border: 1px dashed var(--card-border); border-radius: 12px; min-height: 200px;
  display: flex; flex-direction: column; align-items: center; justify-content: center;
  gap: 8px; transition: border-color 0.2s, background 0.2s; cursor: pointer;
  position: relative; overflow: hidden; background: var(--card-bg);
}
.overlay-drop-zone img { display: block; width: 100%; height: auto; }
.overlay-drop-zone.drag-over { border-color: var(--accent); background: var(--accent-light); }
.overlay-drop-zone.has-image { border-style: solid; border-radius: 12px 12px 0 0; }
.overlay-drop-zone .drop-icon { font-size: 2.5em; opacity: 0.3; }
.overlay-drop-zone .drop-text { color: var(--hint); font-size: 0.85em; }
.overlay-drop-zone .drop-subtext { color: var(--hint); font-size: 0.75em; opacity: 0.7; }

/* Comparison result area (inside left panel) */
.compare-mode-toggle { display: flex; gap: 0; margin-left: auto; }
.compare-mode-toggle button {
  font-size: 0.7em; padding: 3px 10px; border: 1px solid var(--card-border);
  background: var(--card-bg); color: var(--hint); cursor: pointer; transition: all 0.15s;
}
.compare-mode-toggle button:first-child { border-radius: 8px 0 0 8px; }
.compare-mode-toggle button:last-child { border-radius: 0 8px 8px 0; }
.compare-mode-toggle button + button { border-left: none; }
.compare-mode-toggle button.active { background: var(--accent); color: #fff; border-color: var(--accent); }

/* Slider mode */
.slider-wrap { position: relative; background: var(--card-bg); border: 1px solid var(--card-border); border-radius: 12px; overflow: hidden; }
.slider-wrap .slider-after { position: relative; }
.slider-wrap .slider-after img { display: block; width: 100%; height: auto; }
.slider-wrap .slider-before { position: absolute; top: 0; left: 0; width: 100%; height: 100%; clip-path: inset(0 50% 0 0); }
.slider-wrap .slider-before img { display: block; width: 100%; height: auto; object-fit: contain; background: var(--card-bg); }
.slider-wrap .slider-divider {
  position: absolute; top: 0; width: 3px; height: 100%;
  background: var(--accent); z-index: 5; pointer-events: none; transform: translateX(-50%);
}
.slider-wrap .slider-divider .handle {
  position: absolute; top: 50%; left: 50%; transform: translate(-50%, -50%);
  width: 36px; height: 36px; border-radius: 50%; background: var(--accent);
  border: 3px solid #fff; display: flex; align-items: center; justify-content: center;
  color: #fff; font-size: 0.9em; box-shadow: 0 2px 8px rgba(0,0,0,0.3);
}
.slider-wrap input[type=range] { position: absolute; top: 0; left: 0; width: 100%; height: 100%; opacity: 0; cursor: ew-resize; z-index: 10; margin: 0; }

/* Overlay mode */
.overlay-wrap { position: relative; background: var(--card-bg); border: 1px solid var(--card-border); border-radius: 12px; overflow: hidden; }
.overlay-wrap img.base-layer { display: block; width: 100%; height: auto; }
.overlay-wrap img.top-layer { position: absolute; top: 50%; left: 50%; transform: translate(-50%, -50%); width: 100%; height: 100%; object-fit: contain; pointer-events: none; }
.compare-controls {
  display: flex; align-items: center; gap: 12px; padding: 8px 12px;
  background: var(--header-bg); border: 1px solid var(--card-border); border-radius: 0 0 12px 12px;
  border-top: none; font-size: 0.82em; margin-top: -1px;
}
.compare-controls label { display: flex; align-items: center; gap: 8px; }
.compare-controls input[type=range] { width: 150px; }
.compare-controls button { font-size: 0.8em; padding: 4px 12px; border: 1px solid var(--card-border); border-radius: 6px; background: var(--bg); color: var(--fg); cursor: pointer; transition: background 0.15s; }
.compare-controls button:hover { background: var(--accent-light); border-color: var(--accent); }
.resize-controls { display: flex; align-items: center; gap: 8px; padding: 8px 12px; background: var(--header-bg); border: 1px solid var(--card-border); border-top: none; border-radius: 0 0 12px 12px; font-size: 0.82em; margin-top: -1px; flex-wrap: wrap; }
.resize-controls label { display: flex; align-items: center; gap: 4px; }
.resize-input { width: 70px; padding: 3px 6px; border: 1px solid var(--card-border); border-radius: 5px; background: var(--bg); color: var(--fg); font-size: 0.85em; text-align: center; }
.resize-input:focus { outline: none; border-color: var(--accent); }
.ratio-label { cursor: pointer; color: var(--hint); user-select: none; }
.ratio-label input[type=checkbox] { margin: 0; cursor: pointer; }
.fit-btn { font-size: 0.8em; padding: 3px 10px; border: 1px solid var(--card-border); border-radius: 5px; background: var(--bg); color: var(--fg); cursor: pointer; transition: all 0.15s; white-space: nowrap; margin-left: auto; }
.fit-btn:hover { background: var(--accent-light); border-color: var(--accent); }


@media (max-width: 768px) {
  .source-panels { grid-template-columns: 1fr; }
}"""

  private fun buildJs(): String = """
(function() {
  // === Timeline Setup ===
  var cards = document.querySelectorAll('.card');
  var grid = document.getElementById('timeline-grid');
  var leftArrow = document.querySelector('.scroll-arrow.left');
  var rightArrow = document.querySelector('.scroll-arrow.right');
  var selectedIndex = -1;

  // Add timeline dots and connectors to each card
  cards.forEach(function(card, i) {
    var dot = document.createElement('div');
    dot.className = 'timeline-dot';
    dot.textContent = i + 1;
    card.appendChild(dot);

    var conn = document.createElement('div');
    conn.className = 'timeline-connector';
    card.appendChild(conn);

    card.addEventListener('click', function(e) {
      if (e.target.tagName === 'BUTTON' || e.target.closest('details')) return;
      selectCard(i);
    });
  });

  // Position timeline line to span from first to last card center
  function updateTimelineLine() {
    var line = document.querySelector('.timeline-line');
    if (!line || cards.length < 2) return;
    var first = cards[0], last = cards[cards.length - 1];
    var startX = first.offsetLeft + first.offsetWidth / 2;
    var endX = last.offsetLeft + last.offsetWidth / 2;
    line.style.left = startX + 'px';
    line.style.width = (endX - startX) + 'px';
  }

  function updateTimelineProgress() {
    var progressEl = document.querySelector('.timeline-line .progress');
    if (!progressEl || cards.length < 2) return;
    if (selectedIndex < 0) { progressEl.style.width = '0%'; return; }
    var pct = (selectedIndex / (cards.length - 1)) * 100;
    progressEl.style.width = pct + '%';
  }

  // Scroll arrow visibility
  function updateScrollArrows() {
    if (!grid || !leftArrow || !rightArrow) return;
    var atLeft = grid.scrollLeft <= 10;
    var atRight = grid.scrollLeft >= grid.scrollWidth - grid.clientWidth - 10;
    leftArrow.classList.toggle('hidden', atLeft);
    rightArrow.classList.toggle('hidden', atRight);
  }

  grid.addEventListener('scroll', updateScrollArrows);
  window.addEventListener('resize', function() { updateScrollArrows(); updateTimelineLine(); });

  function selectCard(index) {
    cards.forEach(function(c) { c.classList.remove('selected'); });
    if (index >= 0 && index < cards.length) {
      cards[index].classList.add('selected');
      selectedIndex = index;

      // Update left panel screenshot
      var img = cards[index].querySelector('.card-img-wrapper img');
      var overlayScreenshot = document.getElementById('overlay-screenshot');
      var overlayEmpty = document.getElementById('overlay-empty');

      if (img && img.src) {
        if (overlayScreenshot) {
          overlayScreenshot.src = img.src;
          overlayScreenshot.style.display = 'block';
          overlayScreenshot.onload = function() {
            var dims = document.getElementById('screenshot-dims');
            var sw = overlayScreenshot.naturalWidth;
            var sh = overlayScreenshot.naturalHeight;
            if (dims) dims.textContent = '(' + sw + ' x ' + sh + ')';
            resizeW.value = sw;
            resizeH.value = sh;
          };
        }
        if (overlayEmpty) overlayEmpty.style.display = 'none';
      }

      cards[index].scrollIntoView({ behavior: 'smooth', block: 'nearest', inline: 'center' });
      updateTimelineProgress();
    }
  }

  window.scrollTimeline = function(direction) {
    if (grid) grid.scrollBy({ left: direction * 300, behavior: 'smooth' });
  };

  // === Compare & Overlay (unified) ===
  var compareMode = 'none';
  var activeTab = 'prev';
  var compareResult = document.getElementById('compare-result');
  var resultSlider = document.getElementById('result-slider');
  var resultOverlay = document.getElementById('result-overlay');
  var sliderRange = document.getElementById('slider-range');
  var beforeImg = document.getElementById('before-img');
  var afterImg = document.getElementById('after-img');
  var sliderBefore = document.getElementById('slider-before');
  var sliderDivider = document.getElementById('slider-divider');
  var overlayBase = document.getElementById('overlay-base');
  var overlayTop = document.getElementById('overlay-top');
  var overlayOpacity = document.getElementById('overlay-opacity');
  var opacityControl = document.getElementById('opacity-control');
  var dropZone = document.getElementById('drop-zone');
  var resizeW = document.getElementById('resize-w');
  var resizeH = document.getElementById('resize-h');
  var lockRatio = document.getElementById('lock-ratio');
  var resizeControls = document.getElementById('resize-controls');
  var designNaturalW = 0;
  var designNaturalH = 0;

  var compareLeftSrc = null;
  var compareRightSrc = null;
  var designDataUrl = null;

  // Source tab switching
  document.getElementById('source-tabs').addEventListener('click', function(e) {
    var btn = e.target.closest('button');
    if (!btn) return;
    var tab = btn.dataset.tab;
    if (tab === activeTab) return;
    activeTab = tab;
    this.querySelectorAll('button').forEach(function(b) { b.classList.remove('active'); });
    btn.classList.add('active');
    document.getElementById('tab-prev').style.display = tab === 'prev' ? '' : 'none';
    document.getElementById('tab-design').style.display = tab === 'design' ? '' : 'none';
    updateCompareResult();
  });

  // Compare mode toggle (slider / overlay)
  document.getElementById('compare-mode-toggle').addEventListener('click', function(e) {
    var btn = e.target.closest('button');
    if (!btn) return;
    var mode = btn.dataset.mode;
    if (mode === compareMode) return;
    compareMode = mode;
    this.querySelectorAll('button').forEach(function(b) { b.classList.remove('active'); });
    btn.classList.add('active');
    showCompareMode();
  });

  function showCompareMode() {
    var isNone = compareMode === 'none';
    var isSlider = compareMode === 'slider';
    var isOverlay = compareMode === 'overlay';

    // None: show static screenshot, hide comparison
    sourceLeft.style.display = isNone ? '' : 'none';
    compareResult.style.display = isNone ? 'none' : '';
    compareControls.style.display = isNone ? 'none' : '';

    resultSlider.style.display = isSlider ? '' : 'none';
    resultOverlay.style.display = isOverlay ? '' : 'none';
    opacityControl.style.display = isOverlay ? '' : 'none';

    if (isOverlay && designDataUrl) {
      overlayTop.style.width = (parseInt(resizeW.value) || overlayTop.naturalWidth) + 'px';
      overlayTop.style.height = (parseInt(resizeH.value) || overlayTop.naturalHeight) + 'px';
      overlayTop.style.objectFit = 'fill';
    } else {
      overlayTop.style.width = '100%';
      overlayTop.style.height = '100%';
      overlayTop.style.objectFit = 'contain';
    }
  }

  var sourceLeft = document.getElementById('source-left');
  var compareControls = document.getElementById('compare-controls');
  var modeToggle = document.getElementById('compare-mode-toggle');

  function updateCompareResult() {
    var leftSrc = null;
    var rightSrc = null;

    var overlayScreenshot = document.getElementById('overlay-screenshot');
    if (overlayScreenshot && overlayScreenshot.src && overlayScreenshot.style.display !== 'none') {
      leftSrc = overlayScreenshot.src;
    }

    if (activeTab === 'prev') {
      var prevImg = document.getElementById('prev-step-img');
      if (prevImg && prevImg.src && prevImg.style.display !== 'none') {
        rightSrc = prevImg.src;
      }
    } else {
      rightSrc = designDataUrl;
    }

    if (leftSrc && rightSrc) {
      beforeImg.src = rightSrc;
      afterImg.src = leftSrc;
      overlayBase.src = leftSrc;
      overlayTop.src = rightSrc;
      overlayTop.style.opacity = overlayOpacity.value / 100;

      sliderRange.value = 50;
      sliderBefore.style.clipPath = 'inset(0 50% 0 0)';
      sliderDivider.style.left = '50%';
    }

    showCompareMode();
  }

  // Slider input
  sliderRange.addEventListener('input', function() {
    var val = this.value;
    sliderBefore.style.clipPath = 'inset(0 ' + (100 - val) + '% 0 0)';
    sliderDivider.style.left = val + '%';
  });

  // Compare button on cards
  window.loadCompare = function(index) {
    var card = cards[index];
    if (!card) return;

    var cardImg = card.querySelector('.card-img-wrapper img');
    if (!cardImg || !cardImg.src) return;

    // Compare only updates right panel — left panel (Selected Screenshot) stays unchanged

    activeTab = 'prev';
    var tabs = document.getElementById('source-tabs');
    tabs.querySelectorAll('button').forEach(function(b) { b.classList.remove('active'); });
    tabs.querySelector('[data-tab="prev"]').classList.add('active');
    document.getElementById('tab-prev').style.display = '';
    document.getElementById('tab-design').style.display = 'none';

    var prevImg = document.getElementById('prev-step-img');
    var prevEmpty = document.getElementById('prev-empty');
    prevImg.src = cardImg.src;
    prevImg.style.display = 'block';
    prevEmpty.style.display = 'none';

    // Set resize dimensions from the compare image, default to screenshot size
    var tmpPrev = new Image();
    tmpPrev.onload = function() {
      designNaturalW = tmpPrev.naturalWidth;
      designNaturalH = tmpPrev.naturalHeight;
      var ss = document.getElementById('overlay-screenshot');
      if (ss && ss.naturalWidth > 0) {
        resizeW.value = ss.naturalWidth;
        resizeH.value = ss.naturalHeight;
      } else {
        resizeW.value = designNaturalW;
        resizeH.value = designNaturalH;
      }
    };
    tmpPrev.src = cardImg.src;
    resizeControls.style.display = '';

    compareMode = 'none';
    modeToggle.style.display = 'flex';
    modeToggle.querySelectorAll('button').forEach(function(b) { b.classList.remove('active'); });
    modeToggle.querySelector('[data-mode="none"]').classList.add('active');

    cards.forEach(function(c) {
      c.querySelectorAll('.compare-btn').forEach(function(b) { b.classList.remove('active'); });
    });
    var activeBtn = card.querySelector('.compare-btn');
    if (activeBtn) activeBtn.classList.add('active');

    updateCompareResult();
    document.getElementById('overlay').scrollIntoView({ behavior: 'smooth', block: 'start' });
  };

  // === Design file drop ===
  function handleDesignFile(file) {
    if (!file || !file.type.startsWith('image/')) return;
    var reader = new FileReader();
    reader.onload = function(ev) {
      designDataUrl = ev.target.result;
      initDesignDimensions(designDataUrl);
      dropZone.classList.add('has-image');
      dropZone.innerHTML = '<img src="' + designDataUrl + '"/>';
      resizeControls.style.display = '';

      activeTab = 'design';
      var tabs = document.getElementById('source-tabs');
      tabs.querySelectorAll('button').forEach(function(b) { b.classList.remove('active'); });
      tabs.querySelector('[data-tab="design"]').classList.add('active');
      document.getElementById('tab-prev').style.display = 'none';
      document.getElementById('tab-design').style.display = '';

      compareMode = 'none';
      modeToggle.style.display = 'flex';
      modeToggle.querySelectorAll('button').forEach(function(b) { b.classList.remove('active'); });
      modeToggle.querySelector('[data-mode="none"]').classList.add('active');

      updateCompareResult();
    };
    reader.readAsDataURL(file);
  }

  dropZone.addEventListener('dragover', function(e) {
    e.preventDefault();
    dropZone.classList.add('drag-over');
  });
  dropZone.addEventListener('dragleave', function() {
    dropZone.classList.remove('drag-over');
  });
  dropZone.addEventListener('drop', function(e) {
    e.preventDefault();
    dropZone.classList.remove('drag-over');
    handleDesignFile(e.dataTransfer.files[0]);
  });
  dropZone.addEventListener('click', function() {
    var input = document.createElement('input');
    input.type = 'file';
    input.accept = 'image/*';
    input.onchange = function() { if (input.files[0]) handleDesignFile(input.files[0]); };
    input.click();
  });

  overlayOpacity.addEventListener('input', function() {
    overlayTop.style.opacity = this.value / 100;
  });

  window.clearCompare = function() {
    var prevImg = document.getElementById('prev-step-img');
    var prevEmpty = document.getElementById('prev-empty');
    if (prevImg) { prevImg.src = ''; prevImg.style.display = 'none'; }
    if (prevEmpty) prevEmpty.style.display = '';

    designDataUrl = null;
    designNaturalW = 0;
    designNaturalH = 0;
    dropZone.classList.remove('has-image');
    dropZone.innerHTML = '<div class="drop-icon">&#128444;</div><div class="drop-text">Drop your design file here</div><div class="drop-subtext">PNG, JPG, or Figma export &middot; Click to browse</div>';

    overlayOpacity.value = 50;
    resizeW.value = '';
    resizeH.value = '';
    document.getElementById('resize-controls').style.display = 'none';
    overlayTop.style.width = '100%';
    overlayTop.style.height = '100%';
    overlayTop.style.objectFit = 'contain';
    beforeImg.style.width = '';
    beforeImg.style.height = '';
    beforeImg.style.objectFit = '';
    // Restore static view
    sourceLeft.style.display = '';
    compareResult.style.display = 'none';
    compareControls.style.display = 'none';
    modeToggle.style.display = 'none';
    cards.forEach(function(c) {
      c.querySelectorAll('.compare-btn').forEach(function(b) { b.classList.remove('active'); });
    });
  };

  // === Clipboard Copy ===
  window.copyImage = function(index) {
    var card = cards[index];
    if (!card) return;
    var img = card.querySelector('.card-img-wrapper img');
    if (!img || !img.src) return;

    var canvas = document.createElement('canvas');
    var imgEl = new Image();
    imgEl.crossOrigin = 'anonymous';
    imgEl.onload = function() {
      canvas.width = imgEl.naturalWidth;
      canvas.height = imgEl.naturalHeight;
      var ctx = canvas.getContext('2d');
      ctx.drawImage(imgEl, 0, 0);
      canvas.toBlob(function(blob) {
        if (!blob) return;
        if (navigator.clipboard && navigator.clipboard.write) {
          navigator.clipboard.write([
            new ClipboardItem({ 'image/png': blob })
          ]).then(function() {
            showToast('Copied to clipboard!');
          }).catch(function() {
            fallbackOpen(canvas);
          });
        } else {
          fallbackOpen(canvas);
        }
      }, 'image/png');
    };
    imgEl.src = img.src;
  };

  function fallbackOpen(canvas) {
    var dataUrl = canvas.toDataURL('image/png');
    var w = window.open('');
    if (w) {
      w.document.write('<img src="' + dataUrl + '"/>');
      w.document.title = 'Screenshot';
    }
    showToast('Opened in new tab (clipboard not available via file://)');
  }

  function showToast(msg) {
    var toast = document.createElement('div');
    toast.textContent = msg;
    toast.style.cssText = 'position:fixed;bottom:24px;left:50%;transform:translateX(-50%);background:rgba(0,0,0,0.85);color:#fff;padding:10px 24px;border-radius:10px;font-size:0.85em;z-index:9999;transition:opacity 0.3s;backdrop-filter:blur(8px);';
    document.body.appendChild(toast);
    setTimeout(function() { toast.style.opacity = '0'; }, 1800);
    setTimeout(function() { toast.remove(); }, 2200);
  }

  // === Design Image Resize ===
  resizeW.addEventListener('input', function() {
    var w = parseInt(this.value) || 0;
    if (w <= 0) return;
    if (lockRatio.checked && designNaturalW > 0 && designNaturalH > 0) {
      var h = Math.round(w * designNaturalH / designNaturalW);
      resizeH.value = h;
    }
    applyDesignSize();
  });

  resizeH.addEventListener('input', function() {
    var h = parseInt(this.value) || 0;
    if (h <= 0) return;
    if (lockRatio.checked && designNaturalW > 0 && designNaturalH > 0) {
      var w = Math.round(h * designNaturalW / designNaturalH);
      resizeW.value = w;
    }
    applyDesignSize();
  });

  function getPreviewScale() {
    // Calculate ratio: preview rendered size vs actual image size
    var ss = document.getElementById('overlay-screenshot');
    if (ss && ss.naturalWidth > 0 && ss.clientWidth > 0) {
      return ss.clientWidth / ss.naturalWidth;
    }
    return 1;
  }

  function applyDesignSize() {
    var w = parseInt(resizeW.value) || 0;
    var h = parseInt(resizeH.value) || 0;
    if (w <= 0 || h <= 0) return;

    var scale = getPreviewScale();
    var pw = Math.round(w * scale);
    var ph = Math.round(h * scale);

    // Update Compare With preview image (prev-step or drop-zone)
    var prevStepImg = document.getElementById('prev-step-img');
    if (prevStepImg && prevStepImg.style.display !== 'none') {
      prevStepImg.style.width = pw + 'px';
      prevStepImg.style.height = ph + 'px';
      prevStepImg.style.objectFit = 'fill';
    }
    var dzImg = dropZone.querySelector('img');
    if (dzImg) {
      dzImg.style.width = pw + 'px';
      dzImg.style.height = ph + 'px';
      dzImg.style.objectFit = 'fill';
    }

    // Update Comparison overlay top layer (scaled)
    overlayTop.style.width = pw + 'px';
    overlayTop.style.height = ph + 'px';
    overlayTop.style.objectFit = 'fill';

    // Update Comparison slider before image (scaled)
    beforeImg.style.width = pw + 'px';
    beforeImg.style.height = ph + 'px';
    beforeImg.style.objectFit = 'fill';
  }

  function initDesignDimensions(dataUrl) {
    var tmpImg = new Image();
    tmpImg.onload = function() {
      designNaturalW = tmpImg.naturalWidth;
      designNaturalH = tmpImg.naturalHeight;
      // Default to selected screenshot size so design matches screenshot
      var ss = document.getElementById('overlay-screenshot');
      if (ss && ss.naturalWidth > 0) {
        resizeW.value = ss.naturalWidth;
        resizeH.value = ss.naturalHeight;
      } else {
        resizeW.value = designNaturalW;
        resizeH.value = designNaturalH;
      }
    };
    tmpImg.src = dataUrl;
  }

  window.fitToScreenshot = function() {
    var baseImg = document.getElementById('overlay-base');
    if (!baseImg || !baseImg.naturalWidth) return;
    resizeW.value = baseImg.naturalWidth;
    resizeH.value = baseImg.naturalHeight;
    applyDesignSize();
  };

  // === Init ===
  if (cards.length > 0) selectCard(0);
  setTimeout(function() { updateTimelineLine(); updateScrollArrows(); }, 100);
  window.addEventListener('load', function() { updateTimelineLine(); updateScrollArrows(); });
})();"""
}
