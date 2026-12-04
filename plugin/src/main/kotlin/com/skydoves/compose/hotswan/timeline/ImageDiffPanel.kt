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

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridLayout
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingConstants

/**
 * Three-column image-diff visualizer used by the Snapshot tab.
 * Renders before / after / delta side-by-side for the currently selected
 * [SnapshotEntry]. Falls back to an explanatory placeholder when the entry
 * has no before/after pair (e.g. very first snapshot, manual capture, or a
 * reload routed through the HTTP bridge that bypassed the capture hook).
 */
internal class ImageDiffPanel(
  private val project: Project,
) : JPanel(BorderLayout()) {

  private val beforeView = ImageView("Before")
  private val afterView = ImageView("After")
  private val deltaView = ImageView("Delta")
  private val statsLabel = JLabel(" ").apply {
    horizontalAlignment = SwingConstants.LEFT
    border = JBUI.Borders.empty(2, 8)
    font = font.deriveFont(Font.PLAIN, 11f)
    foreground = JBColor.GRAY
  }
  private val saveDeltaButton = JButton("Save Delta PNG…").apply {
    isEnabled = false
    addActionListener { onSaveDelta() }
  }
  private val placeholder = JLabel(
    "No before/after pair captured for this snapshot yet.",
    SwingConstants.CENTER,
  ).apply {
    foreground = JBColor.GRAY
    font = font.deriveFont(Font.PLAIN, 12f)
  }
  private val tripleRow = JPanel(GridLayout(1, 3, 8, 0)).apply {
    add(beforeView)
    add(afterView)
    add(deltaView)
  }

  private var currentEntry: SnapshotEntry? = null

  init {
    border = JBUI.Borders.empty(4, 8)
    val toolbar = JPanel(BorderLayout()).apply {
      add(statsLabel, BorderLayout.CENTER)
      add(JPanel(FlowLayout(FlowLayout.RIGHT, 4, 0)).apply { add(saveDeltaButton) }, BorderLayout.EAST)
    }
    add(toolbar, BorderLayout.NORTH)
    add(tripleRow, BorderLayout.CENTER)
    showPlaceholder()
  }

  private fun showPlaceholder() {
    tripleRow.isVisible = false
    if (placeholder.parent !== this) add(placeholder, BorderLayout.CENTER)
    placeholder.isVisible = true
    statsLabel.text = " "
    saveDeltaButton.isEnabled = false
    revalidate()
    repaint()
  }

  private fun showTriple() {
    if (placeholder.parent === this) remove(placeholder)
    tripleRow.isVisible = true
    revalidate()
    repaint()
  }

  fun setEntry(entry: SnapshotEntry?) {
    currentEntry = entry
    if (entry == null) {
      showPlaceholder()
      return
    }
    // Load lazily off the EDT.
    ApplicationManager.getApplication().executeOnPooledThread {
      val before = loadOrCache(entry.beforeImageCache, entry.beforeScreenshotFile) { entry.beforeImageCache = it }
      val after = loadOrCache(entry.afterImageCache, entry.screenshotFile) { entry.afterImageCache = it }
      val delta = if (before != null && after != null) {
        entry.deltaImageCache ?: DiffCapture.computeImageDelta(before, after)?.also { entry.deltaImageCache = it }
      } else null
      val stats = if (before != null && after != null) {
        DiffCapture.computeImageDeltaStats(before, after)
      } else null

      ApplicationManager.getApplication().invokeLater {
        if (currentEntry !== entry) return@invokeLater
        if (before == null && after == null) {
          showPlaceholder()
        } else {
          showTriple()
          beforeView.setImage(before)
          afterView.setImage(after)
          deltaView.setImage(delta)
          statsLabel.text = when {
            stats == null && before == null -> "No 'before' image — capture during a hot reload to enable image diff."
            stats == null -> "Image dimensions differ; delta unavailable."
            else -> "Δ ${"%.2f".format(stats.changedPercent)}% (${stats.changedPixels}/${stats.totalPixels} px, max channel Δ=${stats.maxChannelDelta})"
          }
          saveDeltaButton.isEnabled = delta != null
        }
      }
    }
  }

  private fun loadOrCache(cached: BufferedImage?, path: String, store: (BufferedImage) -> Unit): BufferedImage? {
    if (cached != null) return cached
    if (path.isEmpty()) return null
    val file = File(path)
    if (!file.exists()) return null
    return try {
      val img = ImageIO.read(file) ?: return null
      store(img)
      img
    } catch (_: Exception) {
      null
    }
  }

  private fun onSaveDelta() {
    val entry = currentEntry ?: return
    val delta = entry.deltaImageCache ?: return
    val descriptor = FileChooserDescriptorFactory.createSingleFolderDescriptor()
    descriptor.title = "Select Delta PNG Output Directory"
    val dialog = FileChooserFactory.getInstance().createPathChooser(descriptor, project, this)
    dialog.choose(null) { chosen ->
      val dir = chosen.firstOrNull()?.path ?: return@choose
      val out = File(dir, "hotswan_delta_${entry.id}.png")
      try {
        ImageIO.write(delta, "png", out)
      } catch (_: Exception) { /* best-effort */ }
    }
  }

  // ─────────────────────────────────────────────────────────────────────
  //  ImageView: caption + scaled image with letterboxing
  // ─────────────────────────────────────────────────────────────────────

  private class ImageView(caption: String) : JPanel(BorderLayout()) {
    private val captionLabel = JLabel(caption, SwingConstants.CENTER).apply {
      border = JBUI.Borders.empty(2, 0, 4, 0)
      font = font.deriveFont(Font.BOLD, 11f)
    }
    private val canvas = object : JPanel() {
      var img: BufferedImage? = null
      override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val g2 = g as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        val image = img
        if (image == null) {
          g2.color = JBColor.GRAY
          g2.font = font.deriveFont(Font.PLAIN, 11f)
          val msg = "(not available)"
          val fm = g2.fontMetrics
          g2.drawString(msg, (width - fm.stringWidth(msg)) / 2, height / 2)
          return
        }
        val ratio = minOf(width.toDouble() / image.width, height.toDouble() / image.height)
        val sw = (image.width * ratio).toInt()
        val sh = (image.height * ratio).toInt()
        val x = (width - sw) / 2
        val y = (height - sh) / 2
        g2.color = JBColor(Color(0xEC, 0xEC, 0xEC), Color(0x2B, 0x2B, 0x2B))
        g2.fillRect(0, 0, width, height)
        g2.drawImage(image, x, y, sw, sh, null)
        g2.color = JBColor(Color(0xCC, 0xCC, 0xCC), Color(0x4A, 0x4A, 0x4A))
        g2.drawRect(x, y, sw, sh)
      }
    }.apply {
      isOpaque = true
      background = JBColor(Color(0xF6, 0xF6, 0xF6), Color(0x25, 0x25, 0x25))
      preferredSize = Dimension(180, 320)
    }

    init {
      border = BorderFactory.createCompoundBorder(
        BorderFactory.createLineBorder(JBColor(Color(0xDD, 0xDD, 0xDD), Color(0x44, 0x44, 0x44)), 1, true),
        JBUI.Borders.empty(4),
      )
      add(captionLabel, BorderLayout.NORTH)
      add(canvas, BorderLayout.CENTER)
    }

    fun setImage(image: BufferedImage?) {
      canvas.img = image
      canvas.repaint()
    }
  }
}
