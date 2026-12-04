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

import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.skydoves.compose.hotswan.HotSwanService
import com.skydoves.compose.hotswan.HotSwanSettings
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.Path2D
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import javax.imageio.ImageIO
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTextPane
import javax.swing.KeyStroke
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.plaf.basic.BasicScrollBarUI
import javax.swing.text.SimpleAttributeSet
import javax.swing.text.StyleConstants

class ScreenshotTimelinePanel(
  private val project: Project,
) : SnapshotListener, Disposable {

  private val galleryPanel = GalleryFlowPanel()
  private val galleryScroll = JBScrollPane(
    galleryPanel,
    JScrollPane.VERTICAL_SCROLLBAR_NEVER,
    JScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED,
  ).apply {
    border = BorderFactory.createEmptyBorder()
    horizontalScrollBar.setUI(BlueScrollBarUI())
  }

  private val statsLabel = JLabel("")
  private val revertButton = JButton("Revert Code").apply {
    icon = AllIcons.Actions.Rollback
    toolTipText = "Revert source files to this snapshot's state (Cmd+Z to undo)"
    isEnabled = false
    addActionListener { onRevertCode() }
  }
  private val selectButton = JButton("Select Variant").apply {
    icon = AllIcons.Actions.Checked
    toolTipText = "Select this snapshot as the chosen variant. Other snapshots will be removed."
    isEnabled = false
    addActionListener { onSelectVariant() }
  }
  private val diffPane = JTextPane().apply {
    isEditable = false
    font = Font("Monospaced", Font.PLAIN, 12)
  }
  private val imageDiffPanel = ImageDiffPanel(project)
  private val diffModeButton = JButton("Image Diff").apply {
    toolTipText = "Toggle between source diff and before/after image diff"
    preferredSize = Dimension(110, 28)
  }
  private val diffModeCardLayout = java.awt.CardLayout()
  private val diffCardHost = JPanel(diffModeCardLayout)
  private var showingImageDiff: Boolean = false
  private val statusLabel = JLabel("0 snapshots")
  private val clearButton = JButton(AllIcons.Actions.GC).apply {
    toolTipText = "Clear all snapshots"
    preferredSize = Dimension(28, 28)
  }
  private val toggleButton = JButton(AllIcons.Actions.Execute).apply {
    toolTipText = "Start capturing snapshots"
    preferredSize = Dimension(28, 28)
  }
  private val dirLabel = JLabel("Not set")
  private val rootPanel = JPanel(BorderLayout())

  private val entries = mutableListOf<SnapshotEntry>()
  private var selectedEntry: SnapshotEntry? = null
  private val timeFormat = SimpleDateFormat("HH:mm:ss")

  private val settings: HotSwanSettings
    get() = HotSwanSettings.getInstance(project)

  init {
    setupUI()
    val service = HotSwanService.getInstance(project)
    service.snapshotManager.addListener(this)
    updateDirLabel()
    // Load existing snapshots from disk
    loadExistingSnapshots()
    service.snapshotManager.loadDecisions()
  }

  private fun loadExistingSnapshots() {
    val manager = HotSwanService.getInstance(project).snapshotManager
    manager.loadFromDisk()
    val existing = manager.getSnapshots()
    if (existing.isNotEmpty()) {
      entries.addAll(existing)
      selectedEntry = existing.last()
      galleryPanel.rebuildCards() // single revalidate + repaint
      updateSelectionDetails(existing.last())
      statusLabel.text = "${entries.size} snapshots"
    }
  }

  private fun setupUI() {
    // ── Toolbar: Start/Stop | Clear | status | Save to: <dir> [Browse] ──
    val toolbar = JPanel(BorderLayout()).apply {
      border = JBUI.Borders.empty(4, 8)
    }

    toggleButton.addActionListener { onToggle() }

    clearButton.addActionListener {
      HotSwanService.getInstance(project).snapshotManager.clear()
    }

    val browseButton = JButton(AllIcons.Nodes.Folder).apply {
      toolTipText = "Choose screenshot save directory"
      preferredSize = Dimension(28, 28)
      addActionListener { onBrowseDir() }
    }

    dirLabel.font = dirLabel.font.deriveFont(Font.PLAIN, 11f)
    dirLabel.foreground = JBColor.GRAY

    val exportButton = JButton(AllIcons.ToolbarDecorator.Export).apply {
      toolTipText = "Export snapshot as shareable HTML report"
      preferredSize = Dimension(28, 28)
      addActionListener { onExportHtml() }
    }

    val captureButton = JButton(AllIcons.Actions.Dump).apply {
      toolTipText = "Capture screenshot now"
      preferredSize = Dimension(28, 28)
      addActionListener {
        HotSwanService.getInstance(project).captureManualSnapshot()
      }
    }

    val leftPanel = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
      add(toggleButton)
      add(captureButton)
      add(clearButton)
      add(exportButton)
      add(statusLabel)
    }

    val rightPanel = JPanel(FlowLayout(FlowLayout.RIGHT, 4, 0)).apply {
      add(JLabel("Save to:").apply { font = font.deriveFont(Font.PLAIN, 11f) })
      add(dirLabel)
      add(browseButton)
    }

    toolbar.add(leftPanel, BorderLayout.WEST)
    toolbar.add(rightPanel, BorderLayout.EAST)

    // ── Bottom: stats + revert button + diff ──
    statsLabel.border = JBUI.Borders.empty(4, 8)
    statsLabel.font = statsLabel.font.deriveFont(Font.PLAIN, 11f)

    val diffScroll = JBScrollPane(diffPane).apply {
      border = BorderFactory.createEmptyBorder()
    }

    // CardLayout host so the bottom area can flip between source diff and image diff.
    diffCardHost.add(diffScroll, CARD_SOURCE)
    diffCardHost.add(imageDiffPanel, CARD_IMAGE)
    diffModeCardLayout.show(diffCardHost, CARD_SOURCE)
    diffModeButton.addActionListener { toggleDiffMode() }

    val buttonsPanel = JPanel(FlowLayout(FlowLayout.RIGHT, 4, 0)).apply {
      add(diffModeButton)
      add(selectButton)
      add(revertButton)
    }

    val statsBar = JPanel(BorderLayout()).apply {
      add(statsLabel, BorderLayout.CENTER)
      add(buttonsPanel, BorderLayout.EAST)
    }

    val bottomPanel = JPanel(BorderLayout())
    bottomPanel.add(statsBar, BorderLayout.NORTH)
    bottomPanel.add(diffCardHost, BorderLayout.CENTER)

    // ── Split: gallery (75%) / diff (25%) ──
    val splitPane = JSplitPane(JSplitPane.VERTICAL_SPLIT, galleryScroll, bottomPanel)
    splitPane.resizeWeight = 0.75
    splitPane.dividerSize = 4
    splitPane.border = BorderFactory.createEmptyBorder()

    rootPanel.add(toolbar, BorderLayout.NORTH)
    rootPanel.add(splitPane, BorderLayout.CENTER)
  }

  fun getContent(): JComponent = rootPanel

  // ── Actions ──

  private fun onToggle() {
    val manager = HotSwanService.getInstance(project).snapshotManager
    if (manager.isCapturing) {
      manager.stopCapturing()
    } else {
      // Require directory to be set before starting
      if (settings.timelineScreenshotDir.isEmpty()) {
        onBrowseDir()
        // If still empty after browse, don't start
        if (settings.timelineScreenshotDir.isEmpty()) return
      }
      manager.startCapturing()
    }
  }

  private fun onBrowseDir() {
    val descriptor = FileChooserDescriptorFactory.createSingleFolderDescriptor()
    descriptor.title = "Select Screenshot Save Directory"
    val dialog = FileChooserFactory.getInstance().createPathChooser(descriptor, project, rootPanel)
    dialog.choose(null) { chosen ->
      val dir = chosen.firstOrNull()?.path ?: return@choose
      settings.timelineScreenshotDir = dir
      updateDirLabel()
    }
  }

  private fun onExportHtml() {
    if (entries.isEmpty()) {
      NotificationGroupManager.getInstance()
        .getNotificationGroup("Compose HotSwan")
        .createNotification("No snapshots to export", NotificationType.WARNING)
        .notify(project)
      return
    }
    val descriptor = FileChooserDescriptorFactory.createSingleFolderDescriptor()
    descriptor.title = "Export Snapshot Report"
    val dialog = FileChooserFactory.getInstance().createPathChooser(descriptor, project, rootPanel)
    dialog.choose(null) { chosen ->
      val dir = chosen.firstOrNull()?.path ?: return@choose
      val fileName = "hotswan-snapshot-${SimpleDateFormat("yyyyMMdd-HHmmss").format(Date())}.html"
      val outputFile = File(dir, fileName)

      val snapshot = entries.toList()
      ApplicationManager.getApplication().executeOnPooledThread {
        val success = TimelineHtmlExporter.export(snapshot, outputFile)
        ApplicationManager.getApplication().invokeLater {
          if (success) {
            com.intellij.ide.BrowserUtil.browse(outputFile.toURI())
            NotificationGroupManager.getInstance()
              .getNotificationGroup("Compose HotSwan")
              .createNotification(
                "Snapshot exported: ${outputFile.name}",
                NotificationType.INFORMATION,
              )
              .notify(project)
          } else {
            NotificationGroupManager.getInstance()
              .getNotificationGroup("Compose HotSwan")
              .createNotification("Failed to export snapshot", NotificationType.ERROR)
              .notify(project)
          }
        }
      }
    }
  }

  private fun onRevertCode() {
    val entry = selectedEntry ?: return
    if (!SnapshotReverter.canRevert(entry)) return

    val result = Messages.showOkCancelDialog(
      project,
      "Are you sure to revert your code to #${entry.id}?\nYou can always use Cmd+Z to undo.",
      "Revert to Snapshot",
      "Revert",
      "Cancel",
      Messages.getQuestionIcon(),
    )
    if (result != Messages.OK) return

    SnapshotReverter.revertToSnapshot(entry, project)
  }

  private fun onSelectVariant() {
    val entry = selectedEntry ?: return
    if (entries.size < 2) return

    val reason = Messages.showInputDialog(
      project,
      "Why are you selecting snapshot #${entry.id}?",
      "Select Variant",
      Messages.getQuestionIcon(),
    ) ?: return

    val manager = HotSwanService.getInstance(project).snapshotManager
    manager.selectVariant(entry.id, reason)
  }

  private fun updateDirLabel() {
    val dir = settings.timelineScreenshotDir
    if (dir.isEmpty()) {
      dirLabel.text = "Not set"
      dirLabel.toolTipText = "Click browse to choose a screenshot save directory"
    } else {
      val parts = dir.replace("\\", "/").split("/")
      dirLabel.text = if (parts.size > 2) ".../" + parts.takeLast(2).joinToString("/") else dir
      dirLabel.toolTipText = dir
    }
  }

  private fun updateToggleButton(capturing: Boolean) {
    if (capturing) {
      toggleButton.icon = AllIcons.Actions.Suspend
      toggleButton.toolTipText = "Stop capturing snapshots"
    } else {
      toggleButton.icon = AllIcons.Actions.Execute
      toggleButton.toolTipText = "Start capturing snapshots"
    }
  }

  // ── SnapshotListener ──

  override fun onCapturingChanged(capturing: Boolean) {
    ApplicationManager.getApplication().invokeLater { updateToggleButton(capturing) }
  }

  override fun onSnapshotAdded(entry: SnapshotEntry) {
    ApplicationManager.getApplication().invokeLater {
      entries.add(entry)
      selectedEntry = entry
      galleryPanel.rebuildCards() // single revalidate + repaint
      updateSelectionDetails(entry)
      statusLabel.text = "${entries.size} snapshots"

      // Scroll to end after layout settles
      SwingUtilities.invokeLater {
        galleryScroll.horizontalScrollBar.let { it.value = it.maximum }
      }
    }
  }

  override fun onSnapshotRemoved(entry: SnapshotEntry) {
    ApplicationManager.getApplication().invokeLater {
      entries.remove(entry)
      if (selectedEntry?.id == entry.id) {
        selectedEntry = entries.lastOrNull()
        if (selectedEntry != null) {
          updateSelectionDetails(selectedEntry!!)
        } else {
          statsLabel.text = ""
          diffPane.text = ""
          imageDiffPanel.setEntry(null)
          revertButton.isEnabled = false
          selectButton.isEnabled = false
        }
      }
      galleryPanel.rebuildCards() // single revalidate + repaint
      statusLabel.text = "${entries.size} snapshots"
    }
  }

  override fun onSnapshotsCleared() {
    ApplicationManager.getApplication().invokeLater {
      entries.clear()
      selectedEntry = null
      galleryPanel.rebuildCards()
      statsLabel.text = ""
      diffPane.text = ""
      imageDiffPanel.setEntry(null)
      revertButton.isEnabled = false
      selectButton.isEnabled = false
      statusLabel.text = "0 snapshots"
    }
  }

  // ── Selection ──

  private fun selectEntry(entry: SnapshotEntry) {
    selectedEntry = entry
    galleryPanel.repaint()
    updateSelectionDetails(entry)
  }

  private fun updateSelectionDetails(entry: SnapshotEntry) {
    val fileNames = entry.changedFiles.joinToString(", ") { it.substringAfterLast('/') }
    // `Compile:` is shown only when measured; see [statsLabelText].
    statsLabel.text = statsLabelText(entry.classCount, entry.compileTimeMs, fileNames)
    revertButton.isEnabled = SnapshotReverter.canRevert(entry)
    selectButton.isEnabled = entries.size >= 2
    renderDiff(entry.diffs)
    imageDiffPanel.setEntry(entry)
  }

  private fun toggleDiffMode() {
    showingImageDiff = !showingImageDiff
    if (showingImageDiff) {
      diffModeCardLayout.show(diffCardHost, CARD_IMAGE)
      diffModeButton.text = "Source Diff"
      imageDiffPanel.setEntry(selectedEntry)
    } else {
      diffModeCardLayout.show(diffCardHost, CARD_SOURCE)
      diffModeButton.text = "Image Diff"
    }
  }

  private companion object {
    const val CARD_SOURCE = "source"
    const val CARD_IMAGE = "image"
  }

  private fun openGalleryDialog(startEntry: SnapshotEntry) {
    val idx = entries.indexOf(startEntry)
    if (idx < 0) return
    val frame = SwingUtilities.getWindowAncestor(rootPanel) ?: return
    val dialog = GalleryDialog(frame, idx)
    dialog.isVisible = true
  }

  // ── Diff rendering ──

  private fun renderDiff(diffs: Map<String, String>) {
    val doc = diffPane.styledDocument
    doc.remove(0, doc.length)

    val normalAttr = SimpleAttributeSet()
    val addedAttr = SimpleAttributeSet().apply {
      StyleConstants.setForeground(this, JBColor(Color(0x22, 0x8B, 0x22), Color(0x6A, 0xAF, 0x6E)))
    }
    val removedAttr = SimpleAttributeSet().apply {
      StyleConstants.setForeground(this, JBColor(Color(0xCC, 0x33, 0x33), Color(0xF0, 0x7A, 0x5E)))
    }
    val headerAttr = SimpleAttributeSet().apply {
      StyleConstants.setBold(this, true)
      StyleConstants.setForeground(this, JBColor(Color(0x66, 0x66, 0xCC), Color(0x82, 0xB4, 0xE8)))
    }

    for ((filePath, diff) in diffs) {
      doc.insertString(doc.length, "── ${filePath.substringAfterLast('/')} ──\n", headerAttr)
      for (line in diff.lines()) {
        val attr = when {
          line.startsWith("+") && !line.startsWith("+++") -> addedAttr
          line.startsWith("-") && !line.startsWith("---") -> removedAttr
          line.startsWith("@@") -> headerAttr
          else -> normalAttr
        }
        doc.insertString(doc.length, "$line\n", attr)
      }
      doc.insertString(doc.length, "\n", normalAttr)
    }
    diffPane.caretPosition = 0
  }

  override fun dispose() {
    if (!project.isDisposed) {
      HotSwanService.getInstance(project).snapshotManager.removeListener(this)
    }
  }

  // ══════════════════════════════════════════════════
  //  GalleryFlowPanel: thumbnails with flow lines
  // ══════════════════════════════════════════════════

  private class CardRect(val entry: SnapshotEntry, var x: Int, var y: Int, var w: Int, var h: Int)

  private inner class GalleryFlowPanel : JPanel() {

    private val cards = mutableListOf<CardRect>()

    private val cardWidth = 156
    private val labelArea = 28
    // Default card height uses ~9:19.5 mobile ratio + label
    private val defaultCardHeight = (cardWidth * 19.5 / 9).toInt() + labelArea
    private val hGap = 40
    private val vPad = 16

    init {
      layout = null
      isDoubleBuffered = true

      addMouseListener(object : MouseAdapter() {
        override fun mouseClicked(e: MouseEvent) {
          val card = cardAt(e.x, e.y) ?: return
          selectEntry(card.entry)
          if (e.clickCount >= 2) {
            openGalleryDialog(card.entry)
          }
        }

        override fun mousePressed(e: MouseEvent) { showPopupIfNeeded(e) }
        override fun mouseReleased(e: MouseEvent) { showPopupIfNeeded(e) }

        private fun showPopupIfNeeded(e: MouseEvent) {
          if (!e.isPopupTrigger) return
          val card = cardAt(e.x, e.y) ?: return
          val popup = javax.swing.JPopupMenu()
          if (SnapshotReverter.canRevert(card.entry)) {
            val revertItem = javax.swing.JMenuItem("Revert to this snapshot").apply {
              icon = AllIcons.Actions.Rollback
              addActionListener {
                selectEntry(card.entry)
                onRevertCode()
              }
            }
            popup.add(revertItem)
            popup.addSeparator()
          }
          val deleteItem = javax.swing.JMenuItem("Delete").apply {
            addActionListener {
              HotSwanService.getInstance(project).snapshotManager.removeSnapshot(card.entry)
            }
          }
          popup.add(deleteItem)
          popup.show(this@GalleryFlowPanel, e.x, e.y)
        }
      })
    }

    fun rebuildCards() {
      cards.clear()
      var x = hGap / 2
      var maxH = defaultCardHeight
      for (entry in entries) {
        // Compute card height from actual image aspect ratio
        val thumb = entry.thumbnailCache
        val cardH = if (thumb != null && thumb.width > 0) {
          val imgH = (cardWidth.toDouble() / thumb.width * thumb.height).toInt()
          imgH + labelArea
        } else {
          defaultCardHeight
        }
        if (cardH > maxH) maxH = cardH
        cards.add(CardRect(entry, x, vPad, cardWidth, cardH))
        x += cardWidth + hGap
      }
      val totalW = if (cards.isEmpty()) 0 else cards.last().x + cardWidth + hGap / 2
      preferredSize = Dimension(totalW, maxH + vPad * 2)
      revalidate()
      repaint()
    }

    private fun cardAt(mx: Int, my: Int): CardRect? {
      return cards.firstOrNull { mx in it.x..(it.x + it.w) && my in it.y..(it.y + it.h) }
    }

    override fun paintComponent(g: Graphics) {
      super.paintComponent(g)
      val g2 = g as Graphics2D
      g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
      g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)

      if (cards.isEmpty()) {
        g2.color = JBColor.GRAY
        g2.font = g2.font.deriveFont(Font.PLAIN, 13f)
        val msg = if (settings.timelineScreenshotDir.isEmpty()) {
          "Set a screenshot directory and press Start to begin capturing."
        } else {
          "No snapshots yet. Press Start to begin capturing."
        }
        g2.drawString(msg, 20, height / 2)
        return
      }

      // ── Flow connector lines between cards ──
      val lineColor = JBColor(Color(0xBB, 0xBB, 0xBB), Color(0x66, 0x66, 0x66))
      val arrowColor = JBColor(Color(0x40, 0x80, 0xFF), Color(0x50, 0x90, 0xFF))
      g2.stroke = BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)

      for (i in 0 until cards.size - 1) {
        val c1 = cards[i]
        val c2 = cards[i + 1]
        val startX = c1.x + c1.w
        val endX = c2.x
        val midY = c1.y + c1.h / 2

        val ctrlOffset = hGap / 3
        val path = Path2D.Float()
        path.moveTo(startX.toFloat() + 4, midY.toFloat())
        path.curveTo(
          (startX + ctrlOffset).toFloat(), midY.toFloat(),
          (endX - ctrlOffset).toFloat(), midY.toFloat(),
          endX.toFloat() - 4, midY.toFloat(),
        )
        g2.color = lineColor
        g2.draw(path)

        // Arrow head
        g2.color = arrowColor
        val ax = endX - 4
        val ay = midY
        val arrowSize = 6
        g2.fillPolygon(
          intArrayOf(ax, ax - arrowSize, ax - arrowSize),
          intArrayOf(ay, ay - arrowSize / 2, ay + arrowSize / 2),
          3,
        )

        // Step number badge
        val dotX = (startX + endX) / 2
        g2.color = arrowColor
        g2.fillOval(dotX - 8, midY - 8, 16, 16)
        g2.color = JBColor.WHITE
        g2.font = g2.font.deriveFont(Font.BOLD, 9f)
        val numStr = "${i + 1}"
        val fm = g2.fontMetrics
        g2.drawString(numStr, dotX - fm.stringWidth(numStr) / 2, midY + fm.ascent / 2 - 1)
      }

      // ── Draw cards ──
      for (card in cards) {
        drawCard(g2, card)
      }
    }

    private fun drawCard(g2: Graphics2D, card: CardRect) {
      val entry = card.entry
      val isSelected = selectedEntry?.id == entry.id
      val x = card.x
      val y = card.y
      val w = card.w
      val arc = 8
      val imgH = card.h - labelArea
      val labelH = labelArea

      // Card background
      g2.color = if (isSelected) {
        JBColor(Color(0xE8, 0xF0, 0xFF), Color(0x2A, 0x3A, 0x50))
      } else {
        JBColor(Color(0xF8, 0xF8, 0xF8), Color(0x33, 0x33, 0x33))
      }
      g2.fillRoundRect(x, y, w, card.h, arc, arc)

      // Screenshot thumbnail, clipped to the rounded rect so the image respects the corners
      val thumb = entry.thumbnailCache
      if (thumb != null) {
        val prevClip = g2.clip
        g2.clip(java.awt.geom.RoundRectangle2D.Float(x.toFloat(), y.toFloat(), w.toFloat(), card.h.toFloat(), arc.toFloat(), arc.toFloat()))
        g2.drawImage(thumb, x, y, w, imgH, null)
        g2.clip = prevClip
      } else {
        drawNoImage(g2, x, y, w, imgH)
      }

      // Card border, drawn over the image so it is always visible
      g2.color = if (isSelected) {
        JBColor(Color(0x40, 0x80, 0xFF), Color(0x50, 0x90, 0xFF))
      } else {
        JBColor(Color(0xDD, 0xDD, 0xDD), Color(0x55, 0x55, 0x55))
      }
      g2.stroke = BasicStroke(if (isSelected) 2.5f else 1f)
      g2.drawRoundRect(x, y, w, card.h, arc, arc)

      // Time label
      g2.color = JBColor.foreground()
      g2.font = g2.font.deriveFont(Font.PLAIN, 10f)
      val timeStr = timeFormat.format(Date(entry.timestamp))
      val fm = g2.fontMetrics
      g2.drawString(timeStr, x + (w - fm.stringWidth(timeStr)) / 2, y + imgH + labelH / 2 + fm.ascent / 2 - 2)

      // "Latest" badge on the most recent card: right-top, blue
      val isLatest = entries.isNotEmpty() && entry.id == entries.last().id
      if (isLatest) {
        val badge = "Latest"
        g2.font = g2.font.deriveFont(Font.BOLD, 9f)
        val bfm = g2.fontMetrics
        val bw = bfm.stringWidth(badge) + 8
        val bh = 14
        val bx = x + w - bw - 4
        val by = y + 4
        g2.color = JBColor(Color(0x40, 0x80, 0xFF, 0xCC), Color(0x50, 0x90, 0xFF, 0xCC))
        g2.fillRoundRect(bx, by, bw, bh, 6, 6)
        g2.color = Color.WHITE
        g2.drawString(badge, bx + 4, by + bh - 3)
      }
    }

    private fun drawNoImage(g2: Graphics2D, x: Int, y: Int, w: Int, h: Int) {
      g2.color = JBColor(Color(0xEE, 0xEE, 0xEE), Color(0x44, 0x44, 0x44))
      g2.fillRect(x + 2, y + 2, w - 4, h - 4)
      g2.color = JBColor.GRAY
      g2.font = g2.font.deriveFont(Font.PLAIN, 10f)
      val fm = g2.fontMetrics
      val text = "No image"
      g2.drawString(text, x + (w - fm.stringWidth(text)) / 2, y + h / 2 + fm.ascent / 2)
    }
  }

  // ══════════════════════════════════════════════════
  //  GalleryDialog: full-screen viewer with arrows
  // ══════════════════════════════════════════════════

  private inner class GalleryDialog(
    owner: java.awt.Window,
    startIndex: Int,
  ) : JDialog(owner, "Screenshot Gallery", ModalityType.APPLICATION_MODAL) {

    private var currentIndex = startIndex
    private val imageLabel = JLabel("", SwingConstants.CENTER)
    private val infoLabel = JLabel("", SwingConstants.CENTER)
    private val prevButton = JButton(AllIcons.Actions.Back)
    private val nextButton = JButton(AllIcons.Actions.Forward)

    init {
      defaultCloseOperation = DISPOSE_ON_CLOSE
      setSize(800, 700)
      setLocationRelativeTo(owner)

      val contentPanel = JPanel(BorderLayout(0, 4))
      contentPanel.border = JBUI.Borders.empty(8)

      prevButton.toolTipText = "Previous (Left arrow)"
      prevButton.addActionListener { navigate(-1) }
      nextButton.toolTipText = "Next (Right arrow)"
      nextButton.addActionListener { navigate(1) }

      val navLeft = JPanel(BorderLayout()).apply {
        add(prevButton, BorderLayout.CENTER)
        preferredSize = Dimension(40, 40)
      }
      val navRight = JPanel(BorderLayout()).apply {
        add(nextButton, BorderLayout.CENTER)
        preferredSize = Dimension(40, 40)
      }

      infoLabel.font = infoLabel.font.deriveFont(Font.PLAIN, 12f)
      infoLabel.border = JBUI.Borders.empty(4)

      val imageScroll = JBScrollPane(imageLabel).apply {
        border = BorderFactory.createEmptyBorder()
      }

      contentPanel.add(infoLabel, BorderLayout.NORTH)
      contentPanel.add(navLeft, BorderLayout.WEST)
      contentPanel.add(imageScroll, BorderLayout.CENTER)
      contentPanel.add(navRight, BorderLayout.EAST)

      this.contentPane = contentPanel

      val inputMap = contentPanel.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
      val actionMap = contentPanel.actionMap

      inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_LEFT, 0), "prev")
      inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_RIGHT, 0), "next")
      inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "close")

      actionMap.put("prev", object : javax.swing.AbstractAction() {
        override fun actionPerformed(e: java.awt.event.ActionEvent) { navigate(-1) }
      })
      actionMap.put("next", object : javax.swing.AbstractAction() {
        override fun actionPerformed(e: java.awt.event.ActionEvent) { navigate(1) }
      })
      actionMap.put("close", object : javax.swing.AbstractAction() {
        override fun actionPerformed(e: java.awt.event.ActionEvent) { dispose() }
      })

      showImage()
    }

    private fun navigate(delta: Int) {
      val newIdx = currentIndex + delta
      if (newIdx < 0 || newIdx >= entries.size) return
      currentIndex = newIdx
      showImage()
      selectEntry(entries[currentIndex])
    }

    private fun showImage() {
      val entry = entries.getOrNull(currentIndex) ?: return

      prevButton.isEnabled = currentIndex > 0
      nextButton.isEnabled = currentIndex < entries.size - 1

      val timeStr = timeFormat.format(Date(entry.timestamp))
      val files = entry.changedFiles.joinToString(", ") { it.substringAfterLast('/') }
      infoLabel.text = "#${entry.id} | $timeStr | ${entry.classCount} class(es) | $files  (${currentIndex + 1}/${entries.size})"

      val pngFile = File(entry.screenshotFile)
      if (pngFile.exists()) {
        try {
          val image = ImageIO.read(pngFile)
          if (image != null) {
            val maxW = (width * 0.85).toInt()
            val maxH = (height * 0.8).toInt()
            val ratio = minOf(maxW.toDouble() / image.width, maxH.toDouble() / image.height, 1.0)
            val sw = (image.width * ratio).toInt()
            val sh = (image.height * ratio).toInt()
            val scaled = BufferedImage(sw, sh, BufferedImage.TYPE_INT_ARGB)
            val g = scaled.createGraphics()
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g.drawImage(image, 0, 0, sw, sh, null)
            g.dispose()
            imageLabel.icon = javax.swing.ImageIcon(scaled)
            imageLabel.text = null
            return
          }
        } catch (_: Exception) { }
      }
      imageLabel.icon = null
      imageLabel.text = "Screenshot not available"
    }
  }

  // ══════════════════════════════════════════════════
  //  BlueScrollBarUI: branded horizontal scrollbar
  // ══════════════════════════════════════════════════

  private class BlueScrollBarUI : BasicScrollBarUI() {
    private val barHeight = 10
    private val thumbColor = JBColor(Color(0x40, 0x80, 0xFF, 0x99), Color(0x50, 0x90, 0xFF, 0x99))
    private val thumbHoverColor = JBColor(Color(0x40, 0x80, 0xFF, 0xCC), Color(0x50, 0x90, 0xFF, 0xCC))
    private val trackColor = JBColor(Color(0xF0, 0xF0, 0xF0), Color(0x2B, 0x2B, 0x2B))

    override fun getPreferredSize(c: JComponent): Dimension {
      return Dimension(super.getPreferredSize(c).width, barHeight)
    }

    override fun configureScrollBarColors() {
      thumbHighlightColor = thumbColor
      thumbDarkShadowColor = thumbColor
    }

    override fun paintTrack(g: Graphics, c: JComponent, r: java.awt.Rectangle) {
      g.color = trackColor
      g.fillRect(r.x, r.y, r.width, r.height)
    }

    override fun paintThumb(g: Graphics, c: JComponent, r: java.awt.Rectangle) {
      if (r.isEmpty || !scrollbar.isEnabled) return
      val g2 = g as Graphics2D
      g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
      g2.color = if (isThumbRollover) thumbHoverColor else thumbColor
      g2.fillRoundRect(r.x, r.y, r.width, r.height, barHeight, barHeight)
    }

    override fun createDecreaseButton(orientation: Int) = zeroButton()
    override fun createIncreaseButton(orientation: Int) = zeroButton()

    private fun zeroButton() = JButton().apply {
      preferredSize = Dimension(0, 0)
      minimumSize = Dimension(0, 0)
      maximumSize = Dimension(0, 0)
    }
  }
}


/**
 * The Snapshot tab's stats line. Pure so the `Compile:` rule is testable without Swing.
 *
 * `Compile:` appears only when a producer actually measured it. Current producers pass
 * `compileTimeMs = 0L`, and showing `Compile: 0ms` would be a fabricated statistic.
 * [SnapshotEntry.compileTimeMs] round-trips through the persisted JSON, so a producer that measures it
 * will be shown with no change here.
 */
internal fun statsLabelText(classCount: Int, compileTimeMs: Long, fileNames: String): String {
  val compile = compileTimeMs.takeIf { it > 0L }?.let { "Compile: ${it}ms | " }.orEmpty()
  return "$classCount class(es) | ${compile}Changed: $fileNames"
}
