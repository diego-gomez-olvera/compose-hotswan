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
package com.skydoves.compose.hotswan.inspector

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import com.skydoves.compose.hotswan.HotSwanService
import com.skydoves.compose.hotswan.HotSwanStateListener
import com.skydoves.compose.hotswan.LogEntry
import com.skydoves.compose.hotswan.ReloadState
import com.skydoves.compose.hotswan.isArmedForReload
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeCellRenderer
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

class InspectorPanel(
  private val project: Project,
) : InspectorListener, HotSwanStateListener, Disposable {

  private val rootPanel = JPanel(BorderLayout())
  private val cardLayout = CardLayout()
  private val contentPanel = JPanel(cardLayout)
  private val tree = Tree()
  private val groupCountLabel = JLabel("Groups: 0").apply {
    font = font.deriveFont(font.size2D - 1f)
  }
  /**
   * The previous inspector snapshot, the baseline the next one is diffed against. `null` means no
   * baseline (the first snapshot of an inspector session), which is reported as such, never as 0 %.
   */
  private var previousSnapshot: InspectorData? = null

  /** Verdicts for the snapshot currently in [tree]. Read by the renderer and the summary panel. */
  private var currentDiff: SnapshotDiff? = null
  private val toggleButton = JButton("Start Inspector", AllIcons.Actions.Execute)
  private val refreshButton = JButton(AllIcons.Actions.Refresh)
  private val collapseAllButton = JButton(AllIcons.Actions.Collapseall)
  private val expandAllButton = JButton(AllIcons.Actions.Expandall)

  /** Summary panel shown below tree after reload. */
  private val summaryPanel = JPanel().apply {
    layout = BoxLayout(this, BoxLayout.Y_AXIS)
    isVisible = false
    border = BorderFactory.createCompoundBorder(
      JBUI.Borders.customLine(JBColor(Color(200, 200, 200), Color(80, 80, 80)), 1),
      JBUI.Borders.empty(8, 12),
    )
    background = JBColor(Color(245, 245, 250), Color(50, 52, 56))
    isOpaque = true
  }

  private var previousState: ReloadState = ReloadState.IDLE

  init {
    val service = HotSwanService.getInstance(project)
    service.inspectorManager.addListener(this)
    service.addListener(this)

    // Toolbar
    val toolbar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 4))
    toggleButton.apply {
      addActionListener { onToggle() }
    }
    refreshButton.apply {
      toolTipText = "Refresh tree"
      preferredSize = Dimension(28, 28)
      isEnabled = false
      addActionListener { requestTree() }
    }
    collapseAllButton.apply {
      toolTipText = "Collapse all"
      preferredSize = Dimension(28, 28)
      isEnabled = false
      addActionListener {
        val root = tree.model?.root as? DefaultMutableTreeNode ?: return@addActionListener
        collapseAll(root)
      }
    }
    expandAllButton.apply {
      toolTipText = "Expand all"
      preferredSize = Dimension(28, 28)
      isEnabled = false
      addActionListener {
        expandAllNodes()
      }
    }

    toolbar.add(toggleButton)
    toolbar.add(refreshButton)
    toolbar.add(collapseAllButton)
    toolbar.add(expandAllButton)
    toolbar.add(groupCountLabel)

    // Empty state
    val emptyPanel = JPanel(BorderLayout())
    val emptyLabel = JLabel(
      "<html><center>Click <b>Start Inspector</b> to begin inspecting<br>the composition tree on your device.</center></html>",
      SwingConstants.CENTER,
    )
    emptyLabel.foreground = JBColor(Color(130, 130, 130), Color(120, 120, 120))
    emptyPanel.add(emptyLabel, BorderLayout.CENTER)

    // Tree panel
    tree.isRootVisible = false
    tree.showsRootHandles = true
    tree.cellRenderer = InspectorTreeCellRenderer { groupIndex ->
      currentDiff?.deltaOf(groupIndex) ?: GroupDelta.NO_BASELINE
    }
    tree.addMouseListener(object : MouseAdapter() {
      override fun mouseClicked(e: MouseEvent) {
        if (e.clickCount == 2) {
          val treeNode = tree.lastSelectedPathComponent as? DefaultMutableTreeNode ?: return
          val node = treeNode.userObject as? InspectorTreeNode ?: return
          navigateToSource(node.sourceInfo)
        }
      }

      override fun mousePressed(e: MouseEvent) { if (e.isPopupTrigger) showNodePopup(e) }
      override fun mouseReleased(e: MouseEvent) { if (e.isPopupTrigger) showNodePopup(e) }
    })
    val treePanel = JBScrollPane(tree)

    // Tree + summary wrapper
    val treeWithSummary = JPanel(BorderLayout())
    treeWithSummary.add(treePanel, BorderLayout.CENTER)
    treeWithSummary.add(summaryPanel, BorderLayout.SOUTH)

    contentPanel.add(emptyPanel, CARD_EMPTY)
    contentPanel.add(treeWithSummary, CARD_TREE)
    cardLayout.show(contentPanel, CARD_EMPTY)

    rootPanel.add(toolbar, BorderLayout.NORTH)
    rootPanel.add(contentPanel, BorderLayout.CENTER)
  }

  fun getContent(): JComponent = rootPanel

  // -- InspectorListener --

  override fun onTreeUpdated(data: InspectorData) {
    SwingUtilities.invokeLater {
      groupCountLabel.text = "Groups: ${data.totalGroups} (${data.compositionCount} compositions)"

      // The successive-snapshot diff. `previousSnapshot == null` (first snapshot of the session)
      // produces a NO_BASELINE diff, which reports "not measurable yet" rather than 0 %.
      val diff = CompositionSnapshotDiff.diff(previousSnapshot, data)
      currentDiff = diff
      previousSnapshot = data

      val model = buildTreeModel(data.nodes)
      tree.model = model
      val root = model.root as DefaultMutableTreeNode

      // Always expand first 3 levels
      expandToLevel(root, 3, 0)

      val inspectorManager = HotSwanService.getInstance(project).inspectorManager

      // Find node matching the changed file and scroll to it
      val changedFiles = inspectorManager.lastChangedFileNames
      val matchingPath = if (changedFiles.isNotEmpty()) {
        findNodeMatchingFiles(root, changedFiles)
      } else null

      if (matchingPath != null) {
        // Expand full path to the matching node
        var p: TreePath? = matchingPath
        while (p?.parentPath != null) {
          tree.expandPath(p.parentPath)
          p = p.parentPath
        }
        tree.selectionPath = matchingPath
        tree.scrollPathToVisible(matchingPath)
      }

      // Show the summary as soon as there is something to say: a baseline, or an already recorded reload.
      // Gating on "not the first snapshot" alone would make the no-baseline wording unreachable in the most
      // common flow, reload first and open the Inspector afterwards.
      if (diff.hasBaseline || changedFiles.isNotEmpty() || inspectorManager.lastReloadWasFullRebuild) {
        updateSummaryPanel(data, diff, inspectorManager)
      } else {
        summaryPanel.isVisible = false
      }

      cardLayout.show(contentPanel, CARD_TREE)
    }
  }

  override fun onActiveChanged(active: Boolean) {
    SwingUtilities.invokeLater {
      updateToggleButton(active)
      refreshButton.isEnabled = active
      collapseAllButton.isEnabled = active
      expandAllButton.isEnabled = active
      if (!active) {
        groupCountLabel.text = "Groups: 0"
        tree.model = DefaultTreeModel(DefaultMutableTreeNode("Compositions"))
        summaryPanel.isVisible = false
        // Drop the baseline with the session. The composition keeps running while the inspector is off,
        // so diffing across a stop would attribute arbitrary elapsed activity to the delta.
        previousSnapshot = null
        currentDiff = null
        cardLayout.show(contentPanel, CARD_EMPTY)
      }
    }
  }

  // -- HotSwanStateListener (auto-refresh after reload) --

  override fun onStateChanged(state: ReloadState) {
    // After a reload completes (any busy state -> WATCHING), auto-refresh the tree
    val wasBusy = previousState == ReloadState.RELOADING ||
      previousState == ReloadState.COMPILING ||
      previousState == ReloadState.PREPARING
    // Armed, not `== WATCHING`: a failed reload parks in [ReloadState.ERROR], and gating on WATCHING alone
    // would freeze the tree on the pre-reload composition until the next successful save.
    // `requestInspectorTree` serves the same request in either armed state.
    if (wasBusy && isArmedForReload(state)) {
      val manager = HotSwanService.getInstance(project).inspectorManager
      if (manager.isActive) {
        // Delay to let recomposition settle and socket become available
        ApplicationManager.getApplication().executeOnPooledThread {
          try {
            Thread.sleep(1500) // Wait for recomposition + socket to be free
            val service = HotSwanService.getInstance(project)
            // Only request if still armed (not in another reload cycle).
            if (service.inspectorManager.isActive && isArmedForReload(service.state)) {
              service.requestInspectorTree()
            }
          } catch (_: Exception) { }
        }
      }
    }
    previousState = state
  }

  override fun onLogEntry(entry: LogEntry) {
    // Not used.
  }

  // -- Private --

  private fun onToggle() {
    val manager = HotSwanService.getInstance(project).inspectorManager
    if (manager.isActive) {
      manager.stopInspecting()
    } else {
      manager.startInspecting()
      requestTree()
    }
  }

  private fun updateToggleButton(active: Boolean) {
    if (active) {
      toggleButton.text = "Stop Inspector"
      toggleButton.icon = AllIcons.Actions.Suspend
    } else {
      toggleButton.text = "Start Inspector"
      toggleButton.icon = AllIcons.Actions.Execute
    }
  }

  private fun showNodePopup(e: MouseEvent) {
    val path = tree.getPathForLocation(e.x, e.y) ?: return
    tree.selectionPath = path
    val treeNode = path.lastPathComponent as? DefaultMutableTreeNode ?: return
    val node = treeNode.userObject as? InspectorTreeNode ?: return

    // Parse source location from raw sourceInfo
    val sourceFile = CompositionSnapshotDiff.sourceFileOf(node.sourceInfo)
    val sourceLine = Regex("""(\d+)@""").find(node.sourceInfo)?.groupValues?.get(1) ?: ""
    val location = if (sourceFile.isNotEmpty() && sourceLine.isNotEmpty()) "$sourceFile:$sourceLine" else sourceFile

    val popup = javax.swing.JPopupMenu()
    popup.add(javax.swing.JMenuItem("${node.name}").apply { isEnabled = false })
    popup.addSeparator()
    if (location.isNotEmpty()) {
      popup.add(javax.swing.JMenuItem("Source: $location").apply {
        addActionListener { navigateToSource(node.sourceInfo) }
      })
    }
    popup.add(javax.swing.JMenuItem("Key: ${node.key}").apply { isEnabled = false })
    // Always shown, in all four states, so "not computed" never looks like "not recomposed".
    val delta = currentDiff?.deltaOf(node.groupIndex) ?: GroupDelta.NO_BASELINE
    popup.add(
      javax.swing.JMenuItem("Since previous snapshot: ${CompositionSnapshotDiff.deltaDescription(delta)}")
        .apply { isEnabled = false },
    )
    if (node.sourceInfo.isNotEmpty()) {
      popup.addSeparator()
      popup.add(javax.swing.JMenuItem("Copy Source Info").apply {
        addActionListener {
          val clipboard = java.awt.Toolkit.getDefaultToolkit().systemClipboard
          clipboard.setContents(java.awt.datatransfer.StringSelection(node.sourceInfo), null)
        }
      })
    }
    popup.show(tree, e.x, e.y)
  }

  private fun requestTree() {
    ApplicationManager.getApplication().executeOnPooledThread {
      try {
        val service = HotSwanService.getInstance(project)
        service.requestInspectorTree()
      } catch (e: Exception) {
        SwingUtilities.invokeLater {
          groupCountLabel.text = "Error: ${e.message}"
        }
      }
    }
  }

  /**
   * Navigate IDE editor to the source file and line from a sourceInfo string.
   * Format: "C(FunctionName)N(...)42@1234L56:FileName.kt#hash"
   */
  private fun navigateToSource(sourceInfo: String) {
    if (sourceInfo.isEmpty()) return
    val fileMatch = Regex(""":([^#:]+\.kt)""").find(sourceInfo) ?: return
    val fileName = fileMatch.groupValues[1]
    val lineMatch = Regex("""(\d+)@""").find(sourceInfo)
    val line = lineMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0

    // The index lookup runs off the EDT, where index access is a slow operation; only the navigation runs on it.
    ReadAction.nonBlocking<VirtualFile?> {
      FilenameIndex.getVirtualFilesByName(fileName, GlobalSearchScope.projectScope(project)).firstOrNull()
    }
      .inSmartMode(project)
      .expireWith(this)
      .finishOnUiThread(ModalityState.defaultModalityState()) { vFile ->
        if (vFile != null) OpenFileDescriptor(project, vFile, (line - 1).coerceAtLeast(0), 0).navigate(true)
      }
      .submit(AppExecutorUtil.getAppExecutorService())
  }

  /**
   * Find the first tree node whose sourceInfo references one of the changed files.
   * Matches "FileName.kt" in the sourceInfo string ":FileName.kt#hash".
   */
  private fun findNodeMatchingFiles(root: DefaultMutableTreeNode, fileNames: List<String>): TreePath? {
    val queue = ArrayDeque<DefaultMutableTreeNode>()
    queue.add(root)
    while (queue.isNotEmpty()) {
      val node = queue.removeFirst()
      val inspector = node.userObject as? InspectorTreeNode
      if (inspector != null) {
        val sourceFile = CompositionSnapshotDiff.sourceFileOf(inspector.sourceInfo)
        if (sourceFile.isNotEmpty() && fileNames.any { sourceFile.equals(it, ignoreCase = true) }) {
          return TreePath(node.path)
        }
      }
      for (i in 0 until node.childCount) {
        queue.add(node.getChildAt(i) as DefaultMutableTreeNode)
      }
    }
    return null
  }

  private fun collapseAll(node: DefaultMutableTreeNode) {
    for (i in 0 until node.childCount) {
      collapseAll(node.getChildAt(i) as DefaultMutableTreeNode)
    }
    if (!node.isRoot) {
      tree.collapsePath(TreePath(node.path))
    }
  }

  /** Expand every node in the tree regardless of depth. */
  private fun expandAllNodes() {
    var row = 0
    while (row < tree.rowCount) {
      tree.expandRow(row)
      row++
    }
  }

  private fun expandToLevel(node: DefaultMutableTreeNode, maxLevel: Int, currentLevel: Int) {
    if (currentLevel >= maxLevel) return
    val path = TreePath(node.path)
    tree.expandPath(path)
    for (i in 0 until node.childCount) {
      expandToLevel(node.getChildAt(i) as DefaultMutableTreeNode, maxLevel, currentLevel + 1)
    }
  }

  private fun buildTreeModel(nodes: List<InspectorTreeNode>): DefaultTreeModel {
    val root = DefaultMutableTreeNode("Compositions")
    if (nodes.isEmpty()) return DefaultTreeModel(root)

    val treeNodeMap = mutableMapOf<Int, DefaultMutableTreeNode>()
    for (node in nodes) {
      treeNodeMap[node.groupIndex] = DefaultMutableTreeNode(node)
    }
    for (node in nodes) {
      val treeNode = treeNodeMap[node.groupIndex] ?: continue
      val parent = if (node.parentIndex < 0) root
      else treeNodeMap[node.parentIndex] ?: root
      parent.add(treeNode)
    }
    return DefaultTreeModel(root)
  }

  /** Update the summary panel below the tree after a reload. */
  private fun updateSummaryPanel(
    data: InspectorData,
    diff: SnapshotDiff,
    inspectorManager: InspectorManager,
  ) {
    summaryPanel.removeAll()

    if (inspectorManager.lastReloadWasFullRebuild) {
      // Full rebuild warning banner
      summaryPanel.background = JBColor(Color(255, 248, 220), Color(70, 60, 30))
      summaryPanel.border = BorderFactory.createCompoundBorder(
        JBUI.Borders.customLine(JBColor(Color(220, 190, 100), Color(140, 120, 50)), 1),
        JBUI.Borders.empty(8, 12),
      )

      val warningPanel = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
        isOpaque = false
        alignmentX = Component.LEFT_ALIGNMENT
      }
      warningPanel.add(JLabel("<html><b>Full rebuild triggered</b> — ${escapeHtml(inspectorManager.lastFullRebuildReason)}</html>").apply {
        foreground = JBColor(Color(120, 90, 0), Color(230, 200, 100))
      })
      summaryPanel.add(warningPanel)

      summaryPanel.add(Box.createVerticalStrut(4))

      val tipPanel = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
        isOpaque = false
        alignmentX = Component.LEFT_ALIGNMENT
      }
      tipPanel.add(JLabel("<html><font color='#808080'>Tip: body-only edits take the fast reload path</font></html>"))
      summaryPanel.add(tipPanel)
    } else {
      // Normal reload summary
      summaryPanel.background = JBColor(Color(245, 245, 250), Color(50, 52, 56))
      summaryPanel.border = BorderFactory.createCompoundBorder(
        JBUI.Borders.customLine(JBColor(Color(200, 200, 200), Color(80, 80, 80)), 1),
        JBUI.Borders.empty(8, 12),
      )

      val changedFiles = inspectorManager.lastChangedFileNames
      // Name what actually triggered the refresh (a manual Refresh, or the Inspector opened first) rather
      // than claiming a reload that did not happen.
      val titleLabel = JLabel(
        changedFiles.firstOrNull()
          ?.let { "<html><b>Last Reload: ${escapeHtml(it)}</b></html>" }
          ?: "<html><b>Snapshot comparison</b> — no reload recorded yet</html>",
      )
      titleLabel.alignmentX = Component.LEFT_ALIGNMENT
      summaryPanel.add(titleLabel)
      summaryPanel.add(Box.createVerticalStrut(6))

      // Named groups compiled from the edited file(s). This is a location filter, not a change filter, so
      // it must not double as the blast-radius numerator.
      val matchingNodes = data.nodes.filter { node ->
        if (node.name.isEmpty()) return@filter false
        val sourceFile = CompositionSnapshotDiff.sourceFileOf(node.sourceInfo)
        sourceFile.isNotEmpty() && changedFiles.any { sourceFile.equals(it, ignoreCase = true) }
      }
      val displayNodes = matchingNodes.take(10) // Limit display to 10 items

      val greenColor = JBColor(Color(40, 140, 40), Color(100, 200, 100))
      val grayColor = JBColor(Color(140, 140, 140), Color(120, 120, 120))

      for (node in displayNodes) {
        val sourceFile = CompositionSnapshotDiff.sourceFileOf(node.sourceInfo)
        val sourceLine = Regex("""(\d+)@""").find(node.sourceInfo)?.groupValues?.get(1) ?: ""
        val location = if (sourceFile.isNotEmpty() && sourceLine.isNotEmpty()) "$sourceFile:$sourceLine" else sourceFile
        val delta = diff.deltaOf(node.groupIndex)

        val itemPanel = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
          isOpaque = false
          alignmentX = Component.LEFT_ALIGNMENT
        }
        itemPanel.add(JLabel("<html><b>${escapeHtml(node.name)}</b></html>"))
        if (location.isNotEmpty()) {
          itemPanel.add(JLabel(location).apply {
            foreground = grayColor
            font = font.deriveFont(Font.PLAIN, (font.size - 1).coerceAtLeast(10).toFloat())
          })
        }
        itemPanel.add(JLabel(CompositionSnapshotDiff.deltaLabel(delta)).apply {
          // Green only for the two states that are proof; everything else is grey and says "unknown".
          foreground = if (delta.provesComposerRan) greenColor else grayColor
          font = font.deriveFont(Font.ITALIC, (font.size - 1).coerceAtLeast(10).toFloat())
          toolTipText = CompositionSnapshotDiff.deltaDescription(delta)
        })
        val itemLabel = itemPanel
        itemLabel.alignmentX = Component.LEFT_ALIGNMENT
        itemLabel.border = JBUI.Borders.emptyTop(2)
        summaryPanel.add(itemLabel)
      }

      if (matchingNodes.size > 10) {
        val moreLabel = JLabel(
          "<html><font color='#808080'>... and ${matchingNodes.size - 10} more</font></html>",
        )
        moreLabel.alignmentX = Component.LEFT_ALIGNMENT
        moreLabel.border = JBUI.Borders.emptyTop(2)
        summaryPanel.add(moreLabel)
      }

      summaryPanel.add(Box.createVerticalStrut(6))

      // Blast radius: the successive-snapshot diff, worded as what it measures.
      val blast = CompositionSnapshotDiff.describe(diff, data, changedFiles)
      val blastLines = listOfNotNull(
        blast.headline to true,
        blast.breakdown to false,
        blast.attribution?.let { it to false },
        blast.unknownNote to false,
      )
      for ((text, bold) in blastLines) {
        if (text.isEmpty()) continue
        val linePanel = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
          isOpaque = false
          alignmentX = Component.LEFT_ALIGNMENT
        }
        val body = escapeHtml(text)
        linePanel.add(
          JLabel(if (bold) "<html><b>$body</b></html>" else "<html>$body</html>").apply {
            foreground = if (bold) {
              JBColor(Color(80, 80, 80), Color(170, 170, 170))
            } else {
              grayColor
            }
            toolTipText = BLAST_RADIUS_TOOLTIP
          },
        )
        summaryPanel.add(linePanel)
      }
    }

    summaryPanel.isVisible = true
    summaryPanel.revalidate()
    summaryPanel.repaint()
  }

  private fun escapeHtml(text: String): String =
    text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

  override fun dispose() {
    if (!project.isDisposed) {
      val service = HotSwanService.getInstance(project)
      service.inspectorManager.removeListener(this)
      service.removeListener(this)
    }
  }

  companion object {
    private const val CARD_EMPTY = "empty"
    private const val CARD_TREE = "tree"

    /** Says what the number is and what it is not. */
    private const val BLAST_RADIUS_TOOLTIP: String =
      "<html>Measured by diffing this snapshot against the previous one.<br>" +
        "A group counts only when its shape changed (added, removed, resized, re-sourced, or its " +
        "child list changed) — that is proof the composer re-ran it.<br>" +
        "A group whose shape is identical <b>may or may not</b> have re-composed: Compose exposes " +
        "no per-group execution counter, so the slot table cannot tell.<br>" +
        "The delta covers everything that happened between the two snapshots, not only the reload." +
        "</html>"
  }
}

private class InspectorTreeCellRenderer(
  /** `groupIndex` → what the successive-snapshot diff proved about that group. */
  private val deltaOf: (Int) -> GroupDelta,
) : DefaultTreeCellRenderer() {

  private val recomposedBg = JBColor(Color(255, 230, 180), Color(120, 80, 20))
  private val recomposedBorder = JBColor(Color(255, 180, 80), Color(180, 120, 40))
  private val sourceColor = JBColor(Color(130, 130, 130), Color(140, 140, 140))

  private val nameLabel = JLabel()
  private val keyLabel = JLabel()
  private val panel = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
    isOpaque = false
    add(nameLabel)
    add(keyLabel)
  }

  override fun getTreeCellRendererComponent(
    tree: JTree?,
    value: Any?,
    sel: Boolean,
    expanded: Boolean,
    leaf: Boolean,
    row: Int,
    hasFocus: Boolean,
  ): Component {
    // Let the default renderer handle selection colors and focus border
    super.getTreeCellRendererComponent(tree, value, sel, expanded, leaf, row, hasFocus)

    val treeNode = value as? DefaultMutableTreeNode
    val node = treeNode?.userObject as? InspectorTreeNode
      ?: return super.getTreeCellRendererComponent(tree, value, sel, expanded, leaf, row, hasFocus)

    // Name: bold composable name + child count badge
    val name = node.name.ifEmpty { "Group" }
    val childCount = treeNode.childCount
    val countBadge = if (childCount > 0) " [$childCount]" else ""
    val baseFont = tree?.font ?: nameLabel.font
    nameLabel.font = baseFont.deriveFont(Font.BOLD)
    nameLabel.text = "$name$countBadge"

    // Key: smaller gray secondary text
    val smallerFont = baseFont.deriveFont(Font.PLAIN, (baseFont.size - 2).coerceAtLeast(9).toFloat())
    keyLabel.font = smallerFont
    keyLabel.foreground = sourceColor
    keyLabel.text = "(key=${node.key})"

    // Amber only for groups the snapshot diff proved the composer re-ran. Shape-identical groups are
    // unknown, not "unchanged", so the absence of amber is not a claim.
    if (deltaOf(node.groupIndex).provesComposerRan && !sel) {
      panel.isOpaque = true
      panel.background = recomposedBg
      panel.border = BorderFactory.createCompoundBorder(
        BorderFactory.createLineBorder(recomposedBorder, 1, true),
        BorderFactory.createEmptyBorder(1, 4, 1, 4),
      )
      nameLabel.foreground = JBColor(Color(80, 50, 0), Color(255, 220, 160))
    } else if (sel) {
      panel.isOpaque = false
      panel.border = BorderFactory.createEmptyBorder(1, 4, 1, 4)
      nameLabel.foreground = getTextSelectionColor()
      keyLabel.foreground = getTextSelectionColor()
    } else {
      panel.isOpaque = false
      panel.border = BorderFactory.createEmptyBorder(1, 4, 1, 4)
      nameLabel.foreground = getTextNonSelectionColor()
    }

    return panel
  }
}
