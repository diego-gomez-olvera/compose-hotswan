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

import com.skydoves.compose.hotswan.HotSwanSettings
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList
import javax.imageio.ImageIO

data class DecisionRecord(
  val round: Int,
  val timestamp: Long,
  val selectedSnapshotId: Int,
  val selectedScreenshotFile: String,
  val selectedDiffs: Map<String, String>,
  val reason: String,
  val rejectedVariants: List<RejectedVariant>,
)

data class RejectedVariant(
  val snapshotId: Int,
  val diffs: Map<String, String>,
)

class SnapshotManager(private val settings: HotSwanSettings) {

  private val snapshots = mutableListOf<SnapshotEntry>()
  private val decisions = mutableListOf<DecisionRecord>()
  private val listeners = CopyOnWriteArrayList<SnapshotListener>()
  private var nextId = 1
  private val lock = Any()

  /** Whether anything has restored this session's snapshots from disk yet; see [ensureRestoredFromDisk]. */
  private var restoredFromDisk = false

  @Volatile var isCapturing: Boolean = false
    private set

  fun startCapturing() {
    isCapturing = true
    listeners.forEach { it.onCapturingChanged(true) }
  }

  fun stopCapturing() {
    isCapturing = false
    listeners.forEach { it.onCapturingChanged(false) }
  }

  fun addListener(listener: SnapshotListener) { listeners.add(listener) }
  fun removeListener(listener: SnapshotListener) { listeners.remove(listener) }

  /**
   * Saves a new snapshot: the screenshot is written to the configured directory with a companion `.json`
   * metadata file. Returns null if the directory is not configured.
   */
  fun addSnapshot(
    screenshotBytes: ByteArray?,
    changedFiles: List<String>,
    diffs: Map<String, String>,
    classCount: Int,
    compileTimeMs: Long,
    fileContents: Map<String, String> = emptyMap(),
    beforeScreenshotBytes: ByteArray? = null,
    beforeSkipReason: String = "",
    afterAnchor: String = "",
  ): SnapshotEntry? {
    val dir = settings.timelineScreenshotDir
    if (dir.isEmpty()) return null

    val dirFile = File(dir)
    if (!dirFile.exists()) dirFile.mkdirs()

    val entry: SnapshotEntry
    synchronized(lock) {
      val id = nextId++
      val timestamp = System.currentTimeMillis()
      val baseName = buildBaseName(id, timestamp)
      val useJpeg = settings.timelineScreenshotFormat.equals("JPEG", ignoreCase = true)
      val ext = if (useJpeg) "jpg" else "png"
      val imageFile = File(dirFile, "$baseName.$ext")
      val beforeImageFile = File(dirFile, "${baseName}_before.$ext")
      val jsonFile = File(dirFile, "$baseName.json")

      // Write screenshot
      if (screenshotBytes != null && screenshotBytes.size > 100) {
        if (useJpeg) {
          convertToJpeg(screenshotBytes, imageFile, settings.timelineJpegQuality)
        } else {
          imageFile.writeBytes(screenshotBytes)
        }
      }

      // Write the optional "before" screenshot for the image-diff panel.
      var beforePath = ""
      var beforeReason = beforeSkipReason
      if (beforeScreenshotBytes != null && beforeScreenshotBytes.size > 100) {
        try {
          if (useJpeg) {
            convertToJpeg(beforeScreenshotBytes, beforeImageFile, settings.timelineJpegQuality)
          } else {
            beforeImageFile.writeBytes(beforeScreenshotBytes)
          }
          beforePath = beforeImageFile.absolutePath
          beforeReason = BeforeShotReason.NONE
        } catch (e: Exception) {
          // The bytes existed and the write failed: a distinct outcome from every reason the caller can
          // pass. Naming it keeps the invariant the reply layer relies on: an empty
          // `beforeScreenshotFile` always has a reason next to it.
          beforeReason = "the before image could not be written to $beforeImageFile (${e.message})"
        }
      }

      entry = SnapshotEntry(
        id = id,
        timestamp = timestamp,
        screenshotFile = imageFile.absolutePath,
        changedFiles = changedFiles,
        diffs = diffs,
        classCount = classCount,
        compileTimeMs = compileTimeMs,
        fileContents = fileContents,
        beforeScreenshotFile = beforePath,
        beforeSkipReason = beforeReason,
        afterAnchor = afterAnchor,
      )

      // Write JSON metadata
      writeMetadata(jsonFile, entry)

      // Cache thumbnail
      if (screenshotBytes != null) {
        entry.thumbnailCache = makeThumbnail(screenshotBytes)
      }

      snapshots.add(entry)

      // FIFO eviction
      while (snapshots.size > settings.timelineMaxSnapshots) {
        val removed = snapshots.removeAt(0)
        deleteFiles(removed)
      }
    }
    listeners.forEach { it.onSnapshotAdded(entry) }
    return entry
  }

  fun getSnapshots(): List<SnapshotEntry> {
    ensureRestoredFromDisk()
    synchronized(lock) {
      return snapshots.toList()
    }
  }

  /** Remove a single snapshot and delete its files from disk. */
  fun removeSnapshot(entry: SnapshotEntry) {
    synchronized(lock) {
      snapshots.remove(entry)
      deleteFiles(entry)
    }
    listeners.forEach { it.onSnapshotRemoved(entry) }
  }

  /** Clear all snapshots and delete their files from disk. */
  fun clear() {
    synchronized(lock) {
      for (entry in snapshots) {
        deleteFiles(entry)
      }
      snapshots.clear()
      nextId = 1
      // The files are gone, so a later read path must not try to "restore" them back into an empty list.
      restoredFromDisk = true
    }
    listeners.forEach { it.onSnapshotsCleared() }
  }

  /** Load full-resolution screenshot from disk. */
  fun loadFullScreenshot(entry: SnapshotEntry): ByteArray? {
    val file = File(entry.screenshotFile)
    return if (file.exists()) file.readBytes() else null
  }

  /**
   * Load existing snapshots from the configured screenshot directory.
   * Scans for .json metadata files, sorted by name (chronological).
   */
  fun loadFromDisk() {
    val dir = settings.timelineScreenshotDir
    if (dir.isEmpty()) return
    val dirFile = File(dir)
    if (!dirFile.exists()) return

    // Prefer JSON metadata, but also pick up images that have no metadata file.
    val jsonFiles = (dirFile.listFiles { _, name -> name.startsWith("hotswan_") && name.endsWith(".json") }
      ?: emptyArray()).sortedBy { it.name }
    val imageFiles = (dirFile.listFiles { _, name ->
      name.startsWith("hotswan_") && (name.endsWith(".png") || name.endsWith(".jpg"))
    } ?: emptyArray()).sortedBy { it.name }

    val jsonBasenames = jsonFiles.map { it.nameWithoutExtension }.toSet()

    synchronized(lock) {
      snapshots.clear()

      // Load from JSON metadata
      for (jsonFile in jsonFiles) {
        val entry = readMetadata(jsonFile) ?: continue
        val imgFile = File(entry.screenshotFile)
        if (imgFile.exists()) {
          try {
            entry.thumbnailCache = makeThumbnail(imgFile.readBytes())
          } catch (_: Exception) { }
        }
        snapshots.add(entry)
        if (entry.id >= nextId) nextId = entry.id + 1
      }

      // Load orphan images that have no matching JSON
      for (imgFile in imageFiles) {
        if (imgFile.nameWithoutExtension in jsonBasenames) continue
        // Parse id from filename: hotswan_001_113847.png or .jpg
        val match = Regex("""hotswan_(\d+)_(\d+)""").find(imgFile.nameWithoutExtension) ?: continue
        val id = match.groupValues[1].toIntOrNull() ?: continue
        val entry = SnapshotEntry(
          id = id,
          timestamp = imgFile.lastModified(),
          screenshotFile = imgFile.absolutePath,
          changedFiles = emptyList(),
          diffs = emptyMap(),
          classCount = 0,
          compileTimeMs = 0L,
        )
        try {
          entry.thumbnailCache = makeThumbnail(imgFile.readBytes())
        } catch (_: Exception) { }
        snapshots.add(entry)
        if (entry.id >= nextId) nextId = entry.id + 1
      }

      // Sort by id to ensure correct order
      snapshots.sortBy { it.id }
      // Set here rather than at the top: the early returns above mean the directory is not configured or
      // does not exist yet, a state the user can still leave, so [ensureRestoredFromDisk] must retry.
      restoredFromDisk = true
    }
  }

  /**
   * Restores from disk if nothing has yet, so a caller that never opens the tool window (an MCP or
   * HTTP-only session) still sees the history on disk and `nextId` does not collide with existing ids.
   *
   * Not a plain delegate to [loadFromDisk], which starts with `snapshots.clear()` and would discard
   * snapshots this run recorded. The `isNotEmpty()` guard makes it safe on a read path: once anything is
   * in memory, memory wins and disk is never re-read.
   */
  fun ensureRestoredFromDisk() {
    synchronized(lock) {
      if (restoredFromDisk || snapshots.isNotEmpty()) return
    }
    loadFromDisk()
    loadDecisions()
  }

  // ── Decision History ──

  fun selectVariant(selectedId: Int, reason: String): DecisionRecord? {
    synchronized(lock) {
      val selected = snapshots.find { it.id == selectedId } ?: return null
      val rejected = snapshots.filter { it.id != selectedId }.map { entry ->
        RejectedVariant(snapshotId = entry.id, diffs = entry.diffs)
      }
      val toRemove = snapshots.filter { it.id != selectedId }.toList()

      val record = DecisionRecord(
        round = decisions.size + 1,
        timestamp = System.currentTimeMillis(),
        selectedSnapshotId = selected.id,
        selectedScreenshotFile = selected.screenshotFile,
        selectedDiffs = selected.diffs,
        reason = reason,
        rejectedVariants = rejected,
      )
      decisions.add(record)
      // Cap at 50 decisions
      while (decisions.size > 50) decisions.removeAt(0)

      // Remove rejected snapshots (disk files deleted)
      for (entry in toRemove) {
        snapshots.remove(entry)
        deleteFiles(entry)
      }

      // Persist decisions
      saveDecisions()

      // Notify listeners for each removal
      for (entry in toRemove) {
        listeners.forEach { it.onSnapshotRemoved(entry) }
      }

      return record
    }
  }

  fun getDecisionHistory(): List<DecisionRecord> {
    ensureRestoredFromDisk()
    synchronized(lock) {
      return decisions.toList()
    }
  }

  fun clearDecisionHistory() {
    synchronized(lock) {
      decisions.clear()
      val dir = settings.timelineScreenshotDir
      if (dir.isNotEmpty()) {
        try { File(dir, "decisions.json").delete() } catch (_: Exception) { }
      }
    }
  }

  fun loadDecisions() {
    val dir = settings.timelineScreenshotDir
    if (dir.isEmpty()) return
    val file = File(dir, "decisions.json")
    if (!file.exists()) return
    try {
      val text = file.readText()
      synchronized(lock) {
        decisions.clear()
        decisions.addAll(parseDecisions(text))
      }
    } catch (_: Exception) { }
  }

  private fun saveDecisions() {
    val dir = settings.timelineScreenshotDir
    if (dir.isEmpty()) return
    val file = File(dir, "decisions.json")
    try {
      val sb = StringBuilder("[\n")
      for ((i, d) in decisions.withIndex()) {
        sb.append("  {\n")
        sb.append("    \"round\": ${d.round},\n")
        sb.append("    \"timestamp\": ${d.timestamp},\n")
        sb.append("    \"selectedSnapshotId\": ${d.selectedSnapshotId},\n")
        sb.append("    \"selectedScreenshotFile\": ${escapeJson(d.selectedScreenshotFile)},\n")
        sb.append("    \"reason\": ${escapeJson(d.reason)},\n")
        sb.append("    \"selectedDiffs\": {\n")
        val sdEntries = d.selectedDiffs.entries.toList()
        for ((j, e) in sdEntries.withIndex()) {
          val c = if (j < sdEntries.size - 1) "," else ""
          sb.append("      ${escapeJson(e.key)}: ${escapeJson(e.value)}$c\n")
        }
        sb.append("    },\n")
        sb.append("    \"rejectedVariants\": [\n")
        for ((j, rv) in d.rejectedVariants.withIndex()) {
          sb.append("      {\n")
          sb.append("        \"snapshotId\": ${rv.snapshotId},\n")
          sb.append("        \"diffs\": {\n")
          val rvEntries = rv.diffs.entries.toList()
          for ((k, e) in rvEntries.withIndex()) {
            val c2 = if (k < rvEntries.size - 1) "," else ""
            sb.append("          ${escapeJson(e.key)}: ${escapeJson(e.value)}$c2\n")
          }
          sb.append("        }\n")
          sb.append("      }${if (j < d.rejectedVariants.size - 1) "," else ""}\n")
        }
        sb.append("    ]\n")
        sb.append("  }${if (i < decisions.size - 1) "," else ""}\n")
      }
      sb.append("]\n")
      file.writeText(sb.toString())
    } catch (_: Exception) { }
  }

  private fun parseDecisions(text: String): List<DecisionRecord> {
    // Simplified parsing: extract each object block from the top-level array.
    val result = mutableListOf<DecisionRecord>()
    var pos = text.indexOf('[')
    if (pos < 0) return result
    pos++

    while (pos < text.length) {
      val objStart = text.indexOf('{', pos)
      if (objStart < 0) break
      val objEnd = findMatchingBrace(text, objStart)
      if (objEnd < 0) break
      val block = text.substring(objStart, objEnd + 1)

      val round = extractInt(block, "round") ?: 0
      val timestamp = extractLong(block, "timestamp") ?: 0L
      val selectedId = extractInt(block, "selectedSnapshotId") ?: 0
      val selectedFile = extractString(block, "selectedScreenshotFile") ?: ""
      val reason = extractString(block, "reason") ?: ""
      val selectedDiffs = extractStringMap(block, "selectedDiffs")

      // Parse rejectedVariants array; each has snapshotId + diffs.
      val rejectedVariants = mutableListOf<RejectedVariant>()
      val rvKeyIdx = block.indexOf("\"rejectedVariants\"")
      if (rvKeyIdx >= 0) {
        val rvArrStart = block.indexOf('[', rvKeyIdx)
        if (rvArrStart >= 0) {
          var rvPos = rvArrStart + 1
          while (rvPos < block.length) {
            val rvObjStart = block.indexOf('{', rvPos)
            if (rvObjStart < 0 || rvObjStart > block.indexOf(']', rvArrStart)) break
            val rvObjEnd = findMatchingBrace(block, rvObjStart)
            if (rvObjEnd < 0) break
            val rvBlock = block.substring(rvObjStart, rvObjEnd + 1)
            val rvId = extractInt(rvBlock, "snapshotId") ?: 0
            val rvDiffs = extractStringMap(rvBlock, "diffs")
            rejectedVariants.add(RejectedVariant(rvId, rvDiffs))
            rvPos = rvObjEnd + 1
          }
        }
      }

      result.add(
        DecisionRecord(round, timestamp, selectedId, selectedFile, selectedDiffs, reason, rejectedVariants)
      )
      pos = objEnd + 1
    }
    return result
  }

  private fun buildBaseName(id: Int, timestamp: Long): String {
    val timeStr = SimpleDateFormat("HHmmss").format(Date(timestamp))
    return "hotswan_%03d_%s".format(id, timeStr)
  }

  private fun deleteFiles(entry: SnapshotEntry) {
    try {
      val imgFile = File(entry.screenshotFile)
      imgFile.delete()
      val jsonFile = File(imgFile.parent, imgFile.nameWithoutExtension + ".json")
      jsonFile.delete()
      if (entry.beforeScreenshotFile.isNotEmpty()) {
        File(entry.beforeScreenshotFile).delete()
      }
    } catch (_: Exception) { }
  }

  private fun writeMetadata(file: File, entry: SnapshotEntry) {
    try {
      val sb = StringBuilder()
      sb.appendLine("{")
      sb.appendLine("""  "id": ${entry.id},""")
      sb.appendLine("""  "timestamp": ${entry.timestamp},""")
      sb.appendLine("""  "screenshotFile": ${escapeJson(entry.screenshotFile)},""")
      sb.appendLine("""  "beforeScreenshotFile": ${escapeJson(entry.beforeScreenshotFile)},""")
      sb.appendLine("""  "beforeSkipReason": ${escapeJson(entry.beforeSkipReason)},""")
      sb.appendLine("""  "afterAnchor": ${escapeJson(entry.afterAnchor)},""")
      sb.appendLine("""  "classCount": ${entry.classCount},""")
      sb.appendLine("""  "compileTimeMs": ${entry.compileTimeMs},""")
      sb.appendLine("""  "changedFiles": [${entry.changedFiles.joinToString(",") { escapeJson(it) }}],""")
      sb.appendLine("""  "diffs": {""")
      val diffEntries = entry.diffs.entries.toList()
      for ((i, e) in diffEntries.withIndex()) {
        val comma = if (i < diffEntries.size - 1) "," else ""
        sb.appendLine("    ${escapeJson(e.key)}: ${escapeJson(e.value)}$comma")
      }
      sb.appendLine("  },")
      sb.appendLine("""  "fileContents": {""")
      val contentEntries = entry.fileContents.entries.toList()
      for ((i, e) in contentEntries.withIndex()) {
        val comma = if (i < contentEntries.size - 1) "," else ""
        sb.appendLine("    ${escapeJson(e.key)}: ${escapeJson(e.value)}$comma")
      }
      sb.appendLine("  }")
      sb.appendLine("}")
      file.writeText(sb.toString())
    } catch (_: Exception) { }
  }

  private fun readMetadata(file: File): SnapshotEntry? {
    return try {
      val text = file.readText()
      val id = extractInt(text, "id") ?: return null
      val timestamp = extractLong(text, "timestamp") ?: return null
      val screenshotFile = extractString(text, "screenshotFile") ?: return null
      val classCount = extractInt(text, "classCount") ?: 0
      val compileTimeMs = extractLong(text, "compileTimeMs") ?: 0L
      val beforeScreenshotFile = extractString(text, "beforeScreenshotFile") ?: ""
      // Absent in metadata written before pairing decisions were recorded. An empty before path with an
      // empty reason means "recorded before this was measured", and the reply layer says exactly that.
      val beforeSkipReason = extractString(text, "beforeSkipReason") ?: ""
      val afterAnchor = extractString(text, "afterAnchor") ?: ""

      // Parse changedFiles array using index-based parsing (no regex on large text)
      val changedFiles = extractStringArray(text, "changedFiles")

      // Parse diffs map using index-based parsing
      val diffs = extractStringMap(text, "diffs")

      // Parse fileContents map (may be absent in older snapshots)
      val fileContents = extractStringMap(text, "fileContents")

      SnapshotEntry(
        id = id,
        timestamp = timestamp,
        screenshotFile = screenshotFile,
        changedFiles = changedFiles,
        diffs = diffs,
        classCount = classCount,
        compileTimeMs = compileTimeMs,
        fileContents = fileContents,
        beforeScreenshotFile = beforeScreenshotFile,
        beforeSkipReason = beforeSkipReason,
        afterAnchor = afterAnchor,
      )
    } catch (_: Exception) {
      null
    }
  }

  private fun extractInt(json: String, key: String): Int? {
    val keyStr = "\"$key\""
    val idx = json.indexOf(keyStr)
    if (idx < 0) return null
    val colonIdx = json.indexOf(':', idx + keyStr.length)
    if (colonIdx < 0) return null
    val numStart = json.indexOfFirst(colonIdx + 1) { it.isDigit() }
    if (numStart < 0) return null
    val numEnd = json.indexOfFirst(numStart) { !it.isDigit() }
    val end = if (numEnd < 0) json.length else numEnd
    return json.substring(numStart, end).toIntOrNull()
  }

  private fun extractLong(json: String, key: String): Long? {
    val keyStr = "\"$key\""
    val idx = json.indexOf(keyStr)
    if (idx < 0) return null
    val colonIdx = json.indexOf(':', idx + keyStr.length)
    if (colonIdx < 0) return null
    val numStart = json.indexOfFirst(colonIdx + 1) { it.isDigit() }
    if (numStart < 0) return null
    val numEnd = json.indexOfFirst(numStart) { !it.isDigit() }
    val end = if (numEnd < 0) json.length else numEnd
    return json.substring(numStart, end).toLongOrNull()
  }

  private fun extractString(json: String, key: String): String? {
    val keyStr = "\"$key\""
    val idx = json.indexOf(keyStr)
    if (idx < 0) return null
    val colonIdx = json.indexOf(':', idx + keyStr.length)
    if (colonIdx < 0) return null
    val openQuote = json.indexOf('"', colonIdx + 1)
    if (openQuote < 0) return null
    val closeQuote = findClosingQuote(json, openQuote + 1)
    if (closeQuote < 0) return null
    return unescapeJson(json.substring(openQuote + 1, closeQuote))
  }

  /** Extract a JSON string array: "key": ["a", "b"] */
  private fun extractStringArray(json: String, key: String): List<String> {
    val keyStr = "\"$key\""
    val idx = json.indexOf(keyStr)
    if (idx < 0) return emptyList()
    val bracketOpen = json.indexOf('[', idx + keyStr.length)
    if (bracketOpen < 0) return emptyList()
    val bracketClose = json.indexOf(']', bracketOpen)
    if (bracketClose < 0) return emptyList()
    val block = json.substring(bracketOpen + 1, bracketClose)
    return extractAllStrings(block)
  }

  /** Extract a JSON string map: "key": {"k1": "a", "k2": "b"} */
  private fun extractStringMap(json: String, key: String): Map<String, String> {
    val keyStr = "\"$key\""
    val idx = json.indexOf(keyStr)
    if (idx < 0) return emptyMap()
    val braceOpen = json.indexOf('{', idx + keyStr.length)
    if (braceOpen < 0) return emptyMap()
    val braceClose = findMatchingBrace(json, braceOpen)
    if (braceClose < 0) return emptyMap()
    val block = json.substring(braceOpen + 1, braceClose)
    val result = mutableMapOf<String, String>()
    var pos = 0
    while (pos < block.length) {
      val qOpen = block.indexOf('"', pos)
      if (qOpen < 0) break
      val qClose = findClosingQuote(block, qOpen + 1)
      if (qClose < 0) break
      val mapKey = unescapeJson(block.substring(qOpen + 1, qClose))
      val colon = block.indexOf(':', qClose + 1)
      if (colon < 0) break
      val vOpen = block.indexOf('"', colon + 1)
      if (vOpen < 0) break
      val vClose = findClosingQuote(block, vOpen + 1)
      if (vClose < 0) break
      val mapVal = unescapeJson(block.substring(vOpen + 1, vClose))
      result[mapKey] = mapVal
      pos = vClose + 1
    }
    return result
  }

  /** Find the index of the closing quote, handling backslash escapes. */
  private fun findClosingQuote(s: String, startAfterOpenQuote: Int): Int {
    var i = startAfterOpenQuote
    while (i < s.length) {
      when (s[i]) {
        '\\' -> i += 2 // skip escaped char
        '"' -> return i
        else -> i++
      }
    }
    return -1
  }

  /** Find matching closing brace for an opening brace. */
  private fun findMatchingBrace(s: String, openIdx: Int): Int {
    var depth = 0
    var i = openIdx
    while (i < s.length) {
      when (s[i]) {
        '{' -> depth++
        '}' -> { depth--; if (depth == 0) return i }
        '"' -> { i = findClosingQuote(s, i + 1); if (i < 0) return -1 }
      }
      i++
    }
    return -1
  }

  /** Extract all quoted strings from a block. */
  private fun extractAllStrings(block: String): List<String> {
    val result = mutableListOf<String>()
    var pos = 0
    while (pos < block.length) {
      val qOpen = block.indexOf('"', pos)
      if (qOpen < 0) break
      val qClose = findClosingQuote(block, qOpen + 1)
      if (qClose < 0) break
      result.add(unescapeJson(block.substring(qOpen + 1, qClose)))
      pos = qClose + 1
    }
    return result
  }

  /** Find first index from [startIndex] where predicate matches. */
  private fun String.indexOfFirst(startIndex: Int, predicate: (Char) -> Boolean): Int {
    for (i in startIndex until length) {
      if (predicate(this[i])) return i
    }
    return -1
  }

  private fun escapeJson(s: String): String {
    val escaped = s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")
    return "\"$escaped\""
  }

  private fun unescapeJson(s: String): String {
    return s.replace("\\n", "\n").replace("\\r", "\r").replace("\\t", "\t").replace("\\\"", "\"").replace("\\\\", "\\")
  }

  private fun convertToJpeg(pngBytes: ByteArray, outputFile: File, quality: Int) {
    try {
      val image = ImageIO.read(ByteArrayInputStream(pngBytes)) ?: return
      // JPEG has no alpha: draw onto an opaque background.
      val rgb = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB)
      val g = rgb.createGraphics()
      g.color = java.awt.Color.WHITE
      g.fillRect(0, 0, rgb.width, rgb.height)
      g.drawImage(image, 0, 0, null)
      g.dispose()

      val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
      val param = writer.defaultWriteParam
      param.compressionMode = javax.imageio.ImageWriteParam.MODE_EXPLICIT
      param.compressionQuality = quality.coerceIn(1, 100) / 100f
      javax.imageio.stream.FileImageOutputStream(outputFile).use { out ->
        writer.output = out
        writer.write(null, javax.imageio.IIOImage(rgb, null, null), param)
      }
      writer.dispose()
    } catch (_: Exception) {
      // Fallback: write raw PNG bytes
      outputFile.writeBytes(pngBytes)
    }
  }

  private fun makeThumbnail(pngBytes: ByteArray): BufferedImage? {
    return try {
      val original = ImageIO.read(ByteArrayInputStream(pngBytes)) ?: return null
      val thumbWidth = 156
      val thumbHeight = (original.height.toDouble() / original.width * thumbWidth).toInt()
      val thumbnail = BufferedImage(thumbWidth, thumbHeight, BufferedImage.TYPE_INT_ARGB)
      val g = thumbnail.createGraphics()
      g.drawImage(original, 0, 0, thumbWidth, thumbHeight, null)
      g.dispose()
      thumbnail
    } catch (_: Exception) {
      null
    }
  }
}
