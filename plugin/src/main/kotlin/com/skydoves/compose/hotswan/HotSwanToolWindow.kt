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
package com.skydoves.compose.hotswan

import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.skydoves.compose.hotswan.device.DeviceBridge
import com.skydoves.compose.hotswan.device.DeviceInfo
import com.skydoves.compose.hotswan.stats.StatsSnapshot
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Timer
import java.util.TimerTask
import javax.swing.BorderFactory
import javax.swing.DefaultListCellRenderer
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.SwingConstants
import javax.swing.SwingWorker
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType

class HotSwanToolWindow(private val project: Project) : HotSwanStateListener, Disposable {

  private val logListModel = DefaultListModel<LogEntry>()
  private val logList = JBList(logListModel)
  private val statusLabel = JLabel("IDLE")
  private val connectionLabel = JLabel("Disconnected")
  /**
   * Dispatch-counter telemetry label. Format: `"Dispatch: 1,234,567 (12.3K/s · 87 cls)"`.
   * Top-N hottest classes go into the tooltip (no extra screen real estate). Empty until
   * the first stats snapshot lands; cleared when the connection drops.
   */
  private val dispatchLabel = JLabel(" ")
  private val toggleButton = JButton("Start HotSwan")
  private val deviceChipPanel = JPanel(FlowLayout(FlowLayout.LEFT, 2, 2)).apply {
    maximumSize = Dimension(220, 28)
    isOpaque = false
  }
  private var selectedDeviceSerials = mutableSetOf<String>()
  private var knownDevices = emptyList<DeviceInfo>()

  /**
   * The inputs the last [reconcileDeviceSelection] ran on, or `null` while it has never run. `null` makes the
   * cold-start refresh reconcile even when the visible device list is `[]` and therefore "unchanged"; see
   * [refreshDevices].
   */
  private var lastReconciledSignature: DeviceSelectionSignature? = null
  private val refreshButton = JButton(AllIcons.Actions.Refresh)
  private val cancelButton = JButton(AllIcons.Actions.Cancel)
  private val exportLogsButton = JButton(AllIcons.Actions.Download)
  private val clearLogsButton = JButton(AllIcons.Actions.GC)
  private val rootPanel = JPanel(BorderLayout())

  private val timeFormat = SimpleDateFormat("HH:mm:ss")

  @Volatile private var devicePollTimer: Timer? = null
  @Volatile private var isRefreshing = false
  private var isDeviceConnected = false
  private var isWarmingUp = false
  private var currentState = ReloadState.IDLE

  /**
   * Device selection is editable when not mid-reload: IDLE, WATCHING, or ERROR. The reload plan is re-read from
   * [HotSwanSettings.getSelectedSerials] on every edit, so a mid-session change (add, remove or switch a device,
   * Desktop, or an iOS simulator) takes effect on the next reload with no Stop/Start. Blocked during an in-flight
   * push (PREPARING/COMPILING/RELOADING) so a reload is not retargeted mid-air.
   */
  private fun canSelectDevices(state: ReloadState): Boolean =
    state == ReloadState.IDLE || state == ReloadState.WATCHING || state == ReloadState.ERROR

  /**
   * Which selected reload leg is not running (`android` / `desktop` / `ios` / `+`-joined combos / `""`) and
   * whether the Desktop (JVM) leg is up, pushed by [onLegLivenessChanged]. Read by [buildConnectionText] and the
   * status tooltip, so a dead leg is named instead of hiding behind "READY, Please run your app" / "Disconnected".
   */
  private var deadLeg = ""
  private var desktopLegAlive = false

  init {
    setupUI()
    val service = HotSwanService.getInstance(project)
    service.addListener(this)
    updateUI(service.state)
    updateDeviceChips() // Show placeholder before first poll
    refreshDevices()
    startDevicePolling()
  }

  private fun setupUI() {
    // Top bar: status | (spacer) | refresh + device combo + toggle button
    val topPanel = JPanel(BorderLayout()).apply {
      border = JBUI.Borders.empty(8)

      statusLabel.font = statusLabel.font.deriveFont(Font.BOLD, 13f)
      statusLabel.horizontalAlignment = SwingConstants.LEFT
      add(statusLabel, BorderLayout.WEST)

      // Device selector: refresh button + chip panel + toggle button (all on the right)
      // Clicking chips opens device selection popup
      deviceChipPanel.addMouseListener(object : java.awt.event.MouseAdapter() {
        override fun mouseClicked(e: java.awt.event.MouseEvent?) {
          if (canSelectDevices(currentState)) showDeviceSelectionPopup()
        }
      })
      deviceChipPanel.cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)

      refreshButton.toolTipText = "Refresh device list"
      refreshButton.preferredSize = Dimension(28, 28)
      refreshButton.addActionListener { refreshDevices() }

      toggleButton.icon = AllIcons.Actions.Execute
      toggleButton.addActionListener {
        HotSwanService.getInstance(project).toggle()
      }

      cancelButton.toolTipText = "Cancel current reload"
      cancelButton.preferredSize = Dimension(28, 28)
      cancelButton.isVisible = false
      cancelButton.addActionListener {
        HotSwanService.getInstance(project).cancelCurrentReload()
      }

      exportLogsButton.toolTipText = "Export logs"
      exportLogsButton.preferredSize = Dimension(28, 28)
      exportLogsButton.addActionListener { exportLogs() }

      clearLogsButton.toolTipText = "Clear logs"
      clearLogsButton.preferredSize = Dimension(28, 28)
      clearLogsButton.addActionListener { logListModel.clear() }

      val rightPanel = JPanel(FlowLayout(FlowLayout.RIGHT, 4, 0)).apply {
        add(clearLogsButton)
        add(exportLogsButton)
        add(refreshButton)
        add(deviceChipPanel)
        add(cancelButton)
        add(toggleButton)
      }
      add(rightPanel, BorderLayout.EAST)
    }

    // Connection status bar
    connectionLabel.font = connectionLabel.font.deriveFont(Font.PLAIN, 11f)
    connectionLabel.foreground = JBColor.GRAY
    connectionLabel.border = JBUI.Borders.empty(0, 8, 4, 8)

    // Dispatch counter telemetry, right-aligned next to the connection state. Hidden (empty text) until the
    // first non-null stats snapshot lands.
    dispatchLabel.font = dispatchLabel.font.deriveFont(Font.PLAIN, 11f)
    dispatchLabel.foreground = JBColor.GRAY
    dispatchLabel.border = JBUI.Borders.empty(0, 8, 4, 8)
    dispatchLabel.horizontalAlignment = SwingConstants.RIGHT

    val statusBarPanel = JPanel(BorderLayout()).apply {
      add(connectionLabel, BorderLayout.WEST)
      add(dispatchLabel, BorderLayout.EAST)
    }

    val headerPanel = JPanel(BorderLayout()).apply {
      add(topPanel, BorderLayout.NORTH)
      add(statusBarPanel, BorderLayout.SOUTH)
    }

    // Log area
    logList.cellRenderer = LogEntryCellRenderer()
    logList.fixedCellHeight = 22
    logList.emptyText.apply {
      clear()
      appendText("Compose HotSwan")
      appendLine("Get started at ")
      appendText("hotswan.dev", com.intellij.ui.SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES,
        java.awt.event.ActionListener { BrowserUtil.browse("https://hotswan.dev/") })
    }
    val scrollPane = JBScrollPane(logList).apply {
      border = BorderFactory.createEmptyBorder()
    }

    rootPanel.add(headerPanel, BorderLayout.NORTH)
    rootPanel.add(scrollPane, BorderLayout.CENTER)
  }


  fun getContent(): JComponent = rootPanel

  override fun onStateChanged(state: ReloadState) {
    ApplicationManager.getApplication().invokeLater {
      if (currentState == state) return@invokeLater
      updateUI(state)
    }
  }

  /**
   * Logs an entry; it is not announced with a balloon.
   *
   * The failures that set [LogEntry.isError] are mostly routine and recoverable
   * (`hotReload: connected to 127.0.0.1:8641 but the app closed the connection without replying`,
   * `adb devices failed`, `No connected devices found`), and a red balloon for those reads as something badly
   * wrong. Nothing goes silent: by the time this listener runs, [HotSwanService.addLogEntry] has mirrored the line
   * into `idea.log` ([HotSwanPluginLog]) and the agent bridge's ring buffer, and an `isError` entry has
   * [LogColor.ERROR], which [LogEntryCellRenderer] paints red in this panel. This listener is registered only while
   * the tool window is open, and the reload path raises its own terminal-failure balloon.
   */
  override fun onLogEntry(entry: LogEntry) {
    ApplicationManager.getApplication().invokeLater {
      // Trim excess entries in bulk before adding to avoid per-element repaint
      val excess = logListModel.size - 499
      if (excess > 0) {
        logListModel.removeRange(0, excess - 1)
      }
      logListModel.addElement(entry)
      // Auto-scroll to bottom
      logList.ensureIndexIsVisible(logListModel.size - 1)
    }
  }

  override fun onWarmUpChanged(warming: Boolean) {
    ApplicationManager.getApplication().invokeLater {
      if (isWarmingUp == warming) return@invokeLater
      isWarmingUp = warming
      // Only refresh status when WATCHING: warm-up state only affects the WATCHING display. For other states the
      // upcoming onStateChanged handles the UI update.
      if (currentState == ReloadState.WATCHING) {
        updateUI(currentState)
      }
    }
  }

  override fun onStatsUpdate(snapshot: StatsSnapshot, rateHz: Double) {
    ApplicationManager.getApplication().invokeLater {
      // Don't render stale numbers if the connection indicator already says disconnected: the poller and the
      // indicator gate on the same `pidof <pkg>` poll but can briefly disagree on the boundary tick. With a mixed
      // selection `connected` reports on the Android app, so a live Desktop leg's counters are still current.
      if (!isDeviceConnected && !desktopLegAlive) return@invokeLater
      dispatchLabel.text = formatStatsLabel(snapshot, rateHz)
      dispatchLabel.toolTipText = formatStatsTooltip(snapshot, rateHz)
    }
  }

  /**
   * Per-leg liveness tick: renders the leg a reload would fail on.
   *
   * Touches only the status tooltip and (while disconnected) the connection line: the status text is owned by
   * [updateUI], whose flicker guard compares against `lastStatusText`.
   */
  override fun onLegLivenessChanged(deadLeg: String, desktopLegAlive: Boolean) {
    ApplicationManager.getApplication().invokeLater {
      if (this.deadLeg == deadLeg && this.desktopLegAlive == desktopLegAlive) return@invokeLater
      this.deadLeg = deadLeg
      this.desktopLegAlive = desktopLegAlive
      statusLabel.toolTipText = formatLegTooltip(deadLeg, desktopLegAlive)
      connectionLabel.toolTipText = statusLabel.toolTipText
      // Keep the connection line current without waiting for a `connected` flip; it uses the same
      // [buildConnectionText] as the connection tick, so the two cannot fight.
      if (!isDeviceConnected) {
        connectionLabel.text = buildConnectionText(connected = false, deviceSerial = "", localPort = 0)
        connectionLabel.foreground = if (desktopLegAlive) JBColor(0x5FB865, 0x73C978) else JBColor.GRAY
      }
    }
  }

  override fun onConnectionChanged(connected: Boolean, deviceSerial: String, localPort: Int) {
    ApplicationManager.getApplication().invokeLater {
      // Skip redundant updates to avoid flickering
      if (isDeviceConnected == connected && connectionLabel.text == buildConnectionText(connected, deviceSerial, localPort)) return@invokeLater

      isDeviceConnected = connected
      // One text builder for both branches, so a live Desktop leg with the Android app down cannot read as a
      // bare "Disconnected" here while [onLegLivenessChanged] says otherwise.
      connectionLabel.text = buildConnectionText(connected, deviceSerial, localPort)
      if (connected && deviceSerial.isNotEmpty()) {
        connectionLabel.foreground = JBColor(0x5FB865, 0x73C978)
      } else {
        connectionLabel.foreground = if (desktopLegAlive) JBColor(0x5FB865, 0x73C978) else JBColor.GRAY
        // Clear the dispatch-counter readout: the StatsPoller stops polling on disconnect
        // (see HotSwanService.startConnectionPolling), and stale numbers would mislead. A live Desktop leg is
        // the exception: its poller keeps running, so its numbers are current.
        if (!desktopLegAlive) {
          dispatchLabel.text = " "
          dispatchLabel.toolTipText = null
        }
      }
      // Only refresh status when WATCHING: connection state only affects the WATCHING display ("WATCHING" vs
      // "READY"). Other states have fixed text and the upcoming onStateChanged updates the UI, which avoids
      // blinks when notifyConnectionChanged and updateState fire in quick succession.
      if (currentState == ReloadState.WATCHING) {
        updateUI(currentState)
      }
    }
  }

  private fun buildConnectionText(connected: Boolean, deviceSerial: String, localPort: Int): String =
    formatConnectionStatus(connected, deviceSerial, localPort, desktopLegAlive)

  /**
   * One-line status-bar text for the dispatch counter. Examples:
   *  - `"Dispatch: 1,234 (0/s · 12 cls)"`: first sample, no rate yet
   *  - `"Dispatch: 87,213 (1.2K/s · 47 cls)"`: steady traffic
   *  - `"Dispatch: 2,310,500 (824.0K/s · 91 cls)"`: heavy reload moment
   *
   * Numbers are thousands-separated, rate is humanised (K/M suffix to keep the line short).
   */
  private fun formatStatsLabel(snapshot: StatsSnapshot, rateHz: Double): String {
    val total = String.format("%,d", snapshot.total)
    val rate = humanizeRate(rateHz)
    return "Dispatch: $total ($rate · ${snapshot.tracked} cls)"
  }

  /** Multi-line tooltip with the top-N hottest classes (% of total, dot-converted names). */
  private fun formatStatsTooltip(snapshot: StatsSnapshot, rateHz: Double): String {
    if (snapshot.topN.isEmpty()) return "No dispatches recorded yet."
    val sb = StringBuilder("<html><b>Top dispatch sources</b><br/>")
    val total = snapshot.total.coerceAtLeast(1L)
    for (entry in snapshot.topN) {
      val pct = (entry.count * 100.0 / total)
      val name = entry.className.replace('/', '.')
      sb.append(String.format("%s &nbsp; %,d (%.1f%%)<br/>", name, entry.count, pct))
    }
    sb.append("<br/><i>Rate: ").append(humanizeRate(rateHz)).append("</i></html>")
    return sb.toString()
  }

  /** `824.0K/s` style. Below 1000 returns `"N/s"`; ≥1000 returns `"X.YK/s"`; ≥1_000_000 returns `"X.YM/s"`. */
  private fun humanizeRate(rateHz: Double): String {
    if (rateHz <= 0.0) return "0/s"
    return when {
      rateHz < 1_000.0 -> String.format("%.0f/s", rateHz)
      rateHz < 1_000_000.0 -> String.format("%.1fK/s", rateHz / 1_000.0)
      else -> String.format("%.1fM/s", rateHz / 1_000_000.0)
    }
  }

  private fun startDevicePolling() {
    devicePollTimer = Timer("HotSwanDevicePoll", true).apply {
      schedule(object : TimerTask() {
        override fun run() {
          if (devicePollTimer == null) return  // disposed
          refreshDevices()
        }
      }, 3000L, 3000L)
    }
  }

  private fun refreshDevices() {
    if (isRefreshing || project.isDisposed) return
    isRefreshing = true

    object : SwingWorker<List<DeviceInfo>, Void>() {
      override fun doInBackground(): List<DeviceInfo> {
        val devices = DeviceBridge.listDevicesDetailed(project)
        // Desktop KMP: list a "Desktop" pseudo-device while a JVM-desktop HotSwanV2Server is up. Selecting it
        // routes the reload to `:<module>:hotswanReloadJvmMain`; selecting it alongside a device reloads both in
        // one push. The desktop server binds its own port (DESKTOP_INTERPRETER_PORT = 8621), distinct from the
        // Android port (8601), so the two are detected independently. The adb-forward guard covers a user who
        // set both ports the same.
        val port = DESKTOP_INTERPRETER_PORT
        val desktopUp = isDesktopServerReachable(port) && !DeviceBridge.isPortAdbForwarded(project, port)
        val withDesktop = if (desktopUp) {
          devices + DeviceInfo(DESKTOP_DEVICE_SERIAL, "Desktop (JVM)")
        } else {
          devices
        }
        // iOS-simulator KMP: list every booted simulator as an `iossim:<UDID>` pseudo-device. Selecting one
        // routes shared-module (commonMain/iosMain) edits to `:<module>:hotswanReloadIosSimulatorArm64`.
        // macOS-only and best-effort (empty on non-mac or without Xcode). iOS entries are opt-in (see `done()`).
        return withDesktop + DeviceBridge.listBootedSimulators(project)
      }

      override fun done() {
        try {
          val devices = get()
          val settings = HotSwanSettings.getInstance(project)
          val signature = DeviceSelectionSignature(
            visibleSerials = devices.map { it.serial },
            persistedSelection = settings.getSelectedSerials(),
          )
          // Skip only when both inputs the reconciliation reads (visible devices and the persisted selection)
          // are unchanged; "never reconciled" counts as changed, so a cold start with no adb device and the
          // desktop app closed still draws its chips.
          if (!shouldReconcileDeviceSelection(lastReconciledSignature, signature)) {
            isRefreshing = false
            return
          }
          lastReconciledSignature = signature
          knownDevices = devices

          // Restore and prune in one pure decision ([reconcileDeviceSelection]). A blanket `retainAll(visible)`
          // would drop the Desktop pseudo-device the moment its app exits, or an `iossim:<UDID>` when its
          // simulator shuts down, although the persisted selection every reload reads still targets them.
          selectedDeviceSerials = reconcileDeviceSelection(
            currentSelection = selectedDeviceSerials,
            persistedSelection = signature.persistedSelection,
            visibleSerials = signature.visibleSerials,
          ).toMutableSet()
          updateDeviceChips()
        } catch (_: Exception) {
        } finally {
          isRefreshing = false
        }
      }
    }.execute()
  }

  private fun persistSelectedDevices() {
    val settings = HotSwanSettings.getInstance(project)
    settings.setSelectedSerials(selectedDeviceSerials.toList())
    // If the watcher is running, re-point its targeting so a mid-session switch takes effect (the reload plan is
    // re-read per edit) and the connection indicator follows the new selection. No-op when IDLE.
    HotSwanService.getInstance(project).onDeviceSelectionChanged()
  }

  private fun updateDeviceChips() {
    deviceChipPanel.removeAll()
    val visibleSelected = knownDevices.filter { it.serial in selectedDeviceSerials }
    // A selected target that is currently unreachable has no [DeviceInfo] (the Desktop pseudo-device is listed
    // only while its server answers, a simulator only while it is booted), yet a reload still targets it from the
    // persisted selection. Render each as a dimmed chip so the chip row never claims fewer targets than a reload
    // will push to.
    val offline = offlineSelectedTargets(selectedDeviceSerials, knownDevices.map { it.serial })
    val offlineTips = offline.associate { it.serial to it.tooltip }
    val selected = visibleSelected + offline.map { DeviceInfo(it.serial, it.chipLabel) }

    if (selected.isEmpty()) {
      deviceChipPanel.layout = BorderLayout()
      deviceChipPanel.add(JLabel("Connect your device").apply {
        font = font.deriveFont(Font.ITALIC, 11f)
        foreground = JBColor.GRAY
        horizontalAlignment = SwingConstants.CENTER
        verticalAlignment = SwingConstants.CENTER
      }, BorderLayout.CENTER)
    } else {
      deviceChipPanel.layout = FlowLayout(FlowLayout.LEFT, 2, 2)
      val maxVisible = 2
      for ((i, device) in selected.withIndex()) {
        if (i >= maxVisible) {
          val remaining = selected.size - maxVisible
          deviceChipPanel.add(createDeviceChip("+$remaining").apply {
            toolTipText = selected.drop(maxVisible).joinToString(", ") {
              it.model.ifEmpty { it.serial }
            }
          })
          break
        }
        val label = device.model.ifEmpty { device.serial.takeLast(12) }
        deviceChipPanel.add(
          createDeviceChip(
            label,
            dimmed = device.serial in offlineTips,
            tooltip = offlineTips[device.serial],
          ),
        )
      }
    }
    deviceChipPanel.revalidate()
    deviceChipPanel.repaint()
  }

  /**
   * @param dimmed grey (instead of the connected green) styling for a target that is selected but not currently
   *   reachable: the Desktop pseudo-device whose app is closed, or an unbooted `iossim:<UDID>`.
   * @param tooltip set on both the chip and its label: Swing delivers mouse events to the deepest component, so a
   *   tooltip registered only on the panel would fire on its 1 px border and nowhere else.
   */
  private fun createDeviceChip(label: String, dimmed: Boolean = false, tooltip: String? = null): JPanel {
    return JPanel(BorderLayout()).apply {
      toolTipText = tooltip
      border = BorderFactory.createCompoundBorder(
        BorderFactory.createLineBorder(
          if (dimmed) JBColor(0xBDBDBD, 0x5A5A5A) else JBColor(0x4CAF50, 0x3C7A3E),
          1,
        ),
        JBUI.Borders.empty(2, 6),
      )
      isOpaque = true
      background = if (dimmed) JBColor(0xF0F0F0, 0x3C3F41) else JBColor(0xE8F5E9, 0x2E4B30)
      add(JLabel(label).apply {
        toolTipText = tooltip
        font = font.deriveFont(Font.PLAIN, 11f)
        horizontalAlignment = SwingConstants.CENTER
        verticalAlignment = SwingConstants.CENTER
      }, BorderLayout.CENTER)
    }
  }

  private fun showDeviceSelectionPopup() {
    // A selected pseudo-device survives its app exiting or its simulator shutting down, so it stays listed here
    // even though it is no longer discoverable; otherwise there is no row to turn it off. Listing them also keeps
    // [applyDeviceSelectionChoice]'s carry-over inert (the checkbox decides).
    val offline = offlineSelectedTargets(selectedDeviceSerials, knownDevices.map { it.serial })
    val devices = knownDevices + offline.map { DeviceInfo(it.serial, it.rowLabel) }
    if (devices.isEmpty()) return
    val offlineTips = offline.associate { it.serial to it.tooltip }

    val checkboxPanel = JPanel().apply {
      layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
      border = JBUI.Borders.empty(4)
    }

    val checkboxes = devices.map { device ->
      val displayName = device.model.ifEmpty { device.serial }
      javax.swing.JCheckBox(displayName, device.serial in selectedDeviceSerials).apply {
        border = JBUI.Borders.empty(2, 4)
        toolTipText = offlineTips[device.serial]
      }
    }

    val allSelected = devices.all { it.serial in selectedDeviceSerials }
    val selectAllCb = javax.swing.JCheckBox("Select All", allSelected).apply {
      border = JBUI.Borders.empty(2, 4)
      font = font.deriveFont(Font.BOLD)
      addActionListener {
        checkboxes.forEach { cb -> cb.isSelected = isSelected }
      }
    }

    checkboxes.forEach { checkboxPanel.add(it) }
    checkboxPanel.add(javax.swing.JSeparator())
    checkboxPanel.add(selectAllCb)

    com.intellij.openapi.ui.popup.JBPopupFactory.getInstance()
      .createComponentPopupBuilder(checkboxPanel, null)
      .setTitle("Select Devices")
      .setFocusable(true)
      .setRequestFocus(true)
      .setCancelOnClickOutside(true)
      .setCancelCallback {
        // Rebuilding the selection from the checkboxes alone would drop a selected pseudo-device whose app is
        // closed, and `persistSelectedDevices()` would write that loss through. [applyDeviceSelectionChoice]
        // carries an unshown pseudo-device over; an unchecked box for a shown one still wins, as a deliberate
        // de-selection.
        val before = selectedDeviceSerials.toSet()
        val checked = checkboxes.mapIndexedNotNull { i, cb -> devices[i].serial.takeIf { cb.isSelected } }
        selectedDeviceSerials = applyDeviceSelectionChoice(
          checkedSerials = checked,
          previousSelection = selectedDeviceSerials,
          visibleSerials = devices.map { it.serial },
        ).toMutableSet()
        updateDeviceChips()
        // Persist and notify the watcher only on an actual change: a no-op popup close must not re-log or
        // re-point mid-session targeting.
        if (selectedDeviceSerials != before) persistSelectedDevices()
        true
      }
      .createPopup()
      .showUnderneathOf(deviceChipPanel)
  }

  private var lastStatusText = ""

  private fun updateUI(state: ReloadState) {
    currentState = state
    val presentation = statusPresentation(state, isWarmingUp = isWarmingUp, isDeviceConnected = isDeviceConnected)
    val statusText = presentation.text
    val statusColor = when (presentation.tone) {
      StatusTone.IDLE -> JBColor.GRAY
      StatusTone.PENDING -> JBColor(0xF0C674, 0xF5D68A)
      StatusTone.WATCHING -> JBColor(0x5FB865, 0x73C978)
      StatusTone.PREPARING -> JBColor(0xB48EAD, 0xC9A3C1)
      StatusTone.RELOADING -> JBColor(0x6CA0DC, 0x82B4E8)
    }

    // Skip redundant UI updates to prevent flickering
    if (statusText == lastStatusText) return
    lastStatusText = statusText

    statusLabel.text = statusText
    statusLabel.foreground = statusColor
    val idle = state == ReloadState.IDLE
    if (idle) {
      toggleButton.text = "Start HotSwan"
      toggleButton.icon = AllIcons.Actions.Execute
    } else {
      toggleButton.text = "Stop HotSwan"
      toggleButton.icon = AllIcons.Actions.Suspend
    }
    deviceChipPanel.isEnabled = canSelectDevices(state)
    refreshButton.isEnabled = canSelectDevices(state)
    cancelButton.isVisible = state == ReloadState.COMPILING ||
      state == ReloadState.PREPARING ||
      state == ReloadState.RELOADING

    // Reset connection label when stopped
    if (state == ReloadState.IDLE) {
      connectionLabel.text = "Disconnected"
      connectionLabel.foreground = JBColor.GRAY
    }
  }

  private fun exportLogs() {
    if (logListModel.isEmpty) return
    val descriptor = com.intellij.openapi.fileChooser.FileChooserDescriptorFactory.createSingleFolderDescriptor()
    descriptor.title = "Export HotSwan Logs"
    val dialog = com.intellij.openapi.fileChooser.FileChooserFactory.getInstance()
      .createPathChooser(descriptor, project, rootPanel)
    dialog.choose(null) { chosen ->
      val dir = chosen.firstOrNull()?.path ?: return@choose
      val fileName = "hotswan-logs-${SimpleDateFormat("yyyyMMdd-HHmmss").format(Date())}.txt"
      val file = java.io.File(dir, fileName)
      try {
        file.bufferedWriter().use { writer ->
          for (i in 0 until logListModel.size) {
            val entry = logListModel.getElementAt(i)
            val time = timeFormat.format(Date(entry.timestamp))
            val prefix = logExportPrefix(entry)
            writer.write("[$time] [$prefix] ${entry.message}")
            writer.newLine()
          }
        }
        NotificationGroupManager.getInstance()
          .getNotificationGroup("Compose HotSwan")
          .createNotification("Logs exported: ${file.name}", NotificationType.INFORMATION)
          .notify(project)
      } catch (e: Exception) {
        NotificationGroupManager.getInstance()
          .getNotificationGroup("Compose HotSwan")
          .createNotification("Failed to export logs: ${e.message}", NotificationType.ERROR)
          .notify(project)
      }
    }
  }

  override fun dispose() {
    devicePollTimer?.cancel()
    devicePollTimer = null
    if (!project.isDisposed) {
      HotSwanService.getInstance(project).removeListener(this)
    }
  }

  private inner class LogEntryCellRenderer : DefaultListCellRenderer() {
    override fun getListCellRendererComponent(
      list: JList<*>,
      value: Any?,
      index: Int,
      isSelected: Boolean,
      cellHasFocus: Boolean,
    ): Component {
      val component = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus)
      if (value is LogEntry) {
        val time = timeFormat.format(Date(value.timestamp))
        text = "[$time] ${value.message}"
        // Colour is derived from the explicit flags and (for plain `log` lines) the message text; see
        // [LogEntry.color] / [classifyLogColor]. A hot-reload failure line renders red and success lines green.
        // This is the only place a reload failure is announced in the tool window.
        if (!isSelected) {
          when (value.color) {
            LogColor.ERROR -> foreground = JBColor(0xE8684A, 0xF07A5E)
            LogColor.WARN -> foreground = JBColor(0xD4A017, 0xF0C674)
            LogColor.SUCCESS -> foreground = JBColor(0x59A869, 0x6AAF6E)
            LogColor.NEUTRAL -> if (value.isInfo) foreground = JBColor(0x6CA0DC, 0x82B4E8)
          }
        }
        font = font.deriveFont(Font.PLAIN, 12f)
        border = JBUI.Borders.empty(0, 4)
      }
      return component
    }
  }
}

/**
 * True for the JVM-desktop pseudo-device entry ([DESKTOP_DEVICE_SERIAL]), matched the way [planReloadTargets]
 * matches it (trimmed, case-insensitive), so the chips and the reload legs cannot disagree over a stray
 * `"Desktop"` / `" desktop "` in the persisted list. [pickAdbSerialOrNull] shares this definition.
 */
internal fun isDesktopPseudoSerial(serial: String): Boolean =
  serial.trim().equals(DESKTOP_DEVICE_SERIAL, ignoreCase = true)

/**
 * True for an iOS-simulator pseudo-device entry ([IOS_SERIAL_PREFIX]`<UDID>`), matched the way
 * [planReloadTargets] / [effectiveReloadSelection] match it (trimmed, case-sensitive prefix), so the chips, the
 * reload legs and what may be handed to `adb -s` cannot disagree.
 *
 * The iOS twin of [isDesktopPseudoSerial]: `iossim:<UDID>` is a `simctl` UDID, not an adb serial, and
 * [pickAdbSerialOrNull] must exclude it like every leg-planning site does.
 */
internal fun isIosPseudoSerial(serial: String): Boolean =
  serial.trim().startsWith(IOS_SERIAL_PREFIX)

/**
 * The connection status line. Pure and unit-tested.
 *
 * With an Android device selected alongside a running Desktop app, `connected` reports on the Android app, so the
 * middle branch names a live desktop leg instead of a flat "Disconnected".
 */
internal fun formatConnectionStatus(
  connected: Boolean,
  deviceSerial: String,
  localPort: Int,
  desktopLegAlive: Boolean,
): String = when {
  // iOS-simulator connections resolve to port 0 (no interpreter server), so the "(port ...)" suffix is omitted.
  connected && deviceSerial.isNotEmpty() ->
    if (localPort > 0) "Connected: $deviceSerial (port $localPort)" else "Connected: $deviceSerial"
  desktopLegAlive -> "Desktop (JVM) live · Android app not running"
  else -> "Disconnected"
}

/**
 * Tooltip naming the selected reload leg that is not running, or `null` when there is nothing to explain.
 * Pure and unit-tested. Without it, a user whose Android app had died would see only "READY, Please run your
 * app" with no hint that the desktop half was fine, or vice versa.
 *
 * @param deadLeg the `AppLivenessDecision.deadLeg` vocabulary: `android`, `desktop`, `android+desktop`,
 *   `ios`-containing combos, or `""`.
 */
internal fun formatLegTooltip(deadLeg: String, desktopLegAlive: Boolean): String? = when (deadLeg) {
  "" -> if (desktopLegAlive) "All selected targets are live (Desktop (JVM) included)." else null
  DESKTOP_DEVICE_SERIAL ->
    "Desktop (JVM) app is not running — saves skip the desktop leg. Launch it to reload it."
  "android" ->
    if (desktopLegAlive) {
      "Android app is not running — saves reload the live Desktop (JVM) app only. " +
        "Run the app on the selected device to reload it too."
    } else {
      "Android app is not running — run it on the selected device, or a save has nothing to reload."
    }
  "ios" ->
    "The selected iOS simulator is not booted — boot it (Xcode/simctl), or a save has nothing to " +
      "reload on the iOS leg."
  else ->
    // An `ios`-containing combo names each dead leg verbatim; the 2-leg Android/Desktop combo keeps its own text.
    if ("ios" in deadLeg.split("+")) {
      "Not running: ${deadLeg.replace("+", " + ")} — run/boot the missing target(s); a save reloads " +
        "only the live legs."
    } else {
      "Neither selected target is running (android + desktop) — run the app on the device and/or launch " +
        "the Desktop (JVM) app; a save currently has nothing to reload."
    }
}

/**
 * The two inputs [reconcileDeviceSelection] reads, snapshotted so a refresh can tell "nothing to redo" from "not
 * done yet".
 *
 * @property visibleSerials serials of the devices the refresh could see (`adb devices` plus the Desktop
 *   pseudo-device while its server answers).
 * @property persistedSelection [HotSwanSettings.getSelectedSerials]: authoritative for reloads, and changeable
 *   from outside this window (settings restore, `/api/select-devices`), so a persisted-only change must still
 *   re-render the chips.
 */
internal data class DeviceSelectionSignature(
  val visibleSerials: List<String>,
  val persistedSelection: List<String>,
)

/**
 * Whether a device refresh must re-run [reconcileDeviceSelection]. Pure and unit-tested.
 *
 * `last == null` means "never reconciled", which never equals a signature, so the cold start always reconciles
 * (comparing against an initially empty device list would read a session with no adb device and the desktop app
 * closed as unchanged, and draw no chip). Otherwise this is the "skip redundant work" early return over both
 * reconciliation inputs.
 */
internal fun shouldReconcileDeviceSelection(
  last: DeviceSelectionSignature?,
  current: DeviceSelectionSignature,
): Boolean = last != current

/**
 * Reconciles the tool window's device selection after a device-list refresh. Pure and unit-tested; the Swing
 * refresh only maps its state through it.
 *
 * The persisted selection ([HotSwanSettings.getSelectedSerials]) is authoritative: every reload decision reads it
 * (`HotReloadService` funnels it through [planReloadTargets]). The in-memory `selectedDeviceSerials` only mirrors
 * it, so where the two could disagree about a pseudo-device, the persisted set wins.
 *
 * Rules:
 *  - Seed: a non-empty in-memory selection is the live user intent (the popup writes both sets at once);
 *    otherwise restore the persisted one; otherwise auto-select the visible real devices. Desktop and simulators
 *    stay opt-in.
 *  - Real adb serials are pruned on disconnect (`serial in visible`). Display-only: not written back to settings,
 *    so the persisted serial brings a briefly unplugged device back on the next refresh.
 *  - The Desktop pseudo-device is never pruned. It is visible only while a desktop `HotSwanV2Server` answers,
 *    so pruning would turn "the app is closed for a minute" into "the target is gone" while the reload still
 *    targets it. The reload-side preflight skips an unreachable Desktop leg with an informational note.
 *  - Persisted Desktop membership is mirrored back in, so a selection made outside this window (settings restore,
 *    `/api/select-devices`) shows up as a chip. De-selecting in the popup persists immediately, so this cannot
 *    resurrect a target the user just switched off.
 */
internal fun reconcileDeviceSelection(
  currentSelection: Collection<String>,
  persistedSelection: Collection<String>,
  visibleSerials: Collection<String>,
): Set<String> {
  val visible = visibleSerials.filter { it.isNotBlank() }.toSet()
  val persisted = persistedSelection.filter { it.isNotBlank() }
  val seed: Collection<String> = when {
    currentSelection.isNotEmpty() -> currentSelection
    persisted.isNotEmpty() -> persisted
    // Auto-select real adb devices only: the Desktop pseudo-device and `iossim:<UDID>` simulators are opt-in.
    else -> visible.filterNot { isDesktopPseudoSerial(it) || isIosPseudoSerial(it) }
  }
  // LinkedHashSet: the chip row renders in iteration order, so keep it stable across refreshes.
  val reconciled = LinkedHashSet<String>()
  for (serial in seed) {
    if (serial.isBlank()) continue
    if (isDesktopPseudoSerial(serial)) {
      // Always the canonical spelling: the chip row and the popup rows match the pseudo-device by the constant,
      // so a hand-edited `"Desktop"` in settings must not render as an un-checkable row.
      reconciled.add(DESKTOP_DEVICE_SERIAL)
    } else if (isIosPseudoSerial(serial)) {
      // Never pruned, like Desktop: a shut-down simulator leaves the visible list, but the persisted selection
      // still targets it and its leg validates itself. Kept in the canonical spelling because [planReloadTargets]
      // trims before matching, so a padded `" iossim:X "` is a reload target and needs a chip. A bare `iossim:`
      // (no UDID) targets nothing and can be given no row, so it is dropped.
      iosPseudoUdidOrNull(serial)?.let { reconciled.add(IOS_SERIAL_PREFIX + it) }
    } else if (serial in visible) {
      reconciled.add(serial)
    }
  }
  if (persisted.any { isDesktopPseudoSerial(it) }) reconciled.add(DESKTOP_DEVICE_SERIAL)
  // Mirror persisted `iossim:` selections back in for the same reason as Desktop; de-selection in the popup
  // persists immediately, so this cannot resurrect a target the user just switched off.
  persisted.mapNotNull { iosPseudoUdidOrNull(it) }.forEach { reconciled.add(IOS_SERIAL_PREFIX + it) }
  return reconciled
}

/**
 * Applies an explicit user choice from the device popup: the checked serials, over the devices the popup was able
 * to show. Pure and unit-tested.
 *
 * A selected pseudo-device the popup could not show is carried over, so a closed desktop app or a shut-down
 * simulator is not deleted from the persisted selection; a visible one obeys its checkbox (checking and
 * un-checking are both user intent).
 */
internal fun applyDeviceSelectionChoice(
  checkedSerials: Collection<String>,
  previousSelection: Collection<String>,
  visibleSerials: Collection<String>,
): Set<String> {
  val selection = LinkedHashSet<String>()
  checkedSerials.filterTo(selection) { it.isNotBlank() }
  val desktopWasShown = visibleSerials.any { isDesktopPseudoSerial(it) }
  if (!desktopWasShown && previousSelection.any { isDesktopPseudoSerial(it) }) {
    selection.add(DESKTOP_DEVICE_SERIAL)
  }
  // `iossim:<UDID>` pseudo-devices get the same carry-over. [offlineSelectedTargets] gives every selected
  // simulator a row, so the row is what makes a target removable and this only prevents a loss. A visible
  // simulator's checkbox still wins.
  val shown = visibleSerials.mapTo(HashSet()) { it.trim() }
  previousSelection
    .mapNotNull { iosPseudoUdidOrNull(it) }
    .map { IOS_SERIAL_PREFIX + it }
    .filterNot { it in shown }
    .forEach { selection.add(it) }
  return selection
}

/**
 * A selected target the last device refresh could not see (the Desktop pseudo-device while its app is closed,
 * or an `iossim:<UDID>` simulator that is not booted), rendered so the user can find it and switch it off. Pure
 * and unit-tested: every string a user reads about such a target is decided here.
 *
 * @property serial the canonical selection entry ([DESKTOP_DEVICE_SERIAL] / `iossim:<UDID>`), i.e. what a
 *   checkbox toggles and what [applyDeviceSelectionChoice] writes back.
 * @property rowLabel the device-popup checkbox text. Names the target in full (the whole UDID), because the only
 *   handle the user has on an unbooted simulator is the UDID the reload log prints.
 * @property chipLabel the top-bar chip text. Short: the chip row collapses to `+N` after two entries.
 * @property tooltip shown on both surfaces: what the state means, and both ways out of it.
 */
internal data class OfflineTarget(
  val serial: String,
  val rowLabel: String,
  val chipLabel: String,
  val tooltip: String,
)

/** The Desktop pseudo-device's offline label. */
internal const val DESKTOP_OFFLINE_LABEL: String = "Desktop (not running)"

/**
 * The bare UDID of an `iossim:<UDID>` selection entry, or `null` when [serial] is not one or names no simulator (a
 * bare `iossim:`). Matched and trimmed exactly as [planReloadTargets] does, so a padded `" iossim:X "` (settings
 * restore, `/api/select-devices`, a hand-edited XML) can never be a live reload target with no row in the popup.
 */
internal fun iosPseudoUdidOrNull(serial: String): String? = serial.trim()
  .takeIf { isIosPseudoSerial(it) }
  ?.removePrefix(IOS_SERIAL_PREFIX)
  ?.takeIf { it.isNotEmpty() }

/**
 * Every selected target the popup and the chip row would otherwise be unable to show, as a row. Pure and
 * unit-tested.
 *
 * `refreshDevices` lists only booted simulators, [reconcileDeviceSelection] never prunes an `iossim:` selection
 * (a simulator booted later must still join), and [applyDeviceSelectionChoice] carries an unshown one over. Each
 * rule is right on its own, but together they would leave a shut-down simulator selected with no way to un-tick
 * it. The Desktop pseudo-device gets the same treatment (`Desktop (not running)`).
 *
 * A `Shutdown` simulator and a UDID that names no simulator at all get the same row:
 *  - Neither is auto-dropped. Deciding "deleted" from `simctl` would misread `IosSimStatus.Undetermined` (no
 *    Xcode, a timeout, a non-zero exit) and silently delete a live selection whenever Xcode is briefly
 *    unavailable.
 *  - The user needs the same thing in both states, a switch, and the tooltip names both exits (boot it, or
 *    un-tick it) without telling the user to boot a simulator that may not exist.
 *  - It costs no `xcrun`: rows come from the refresh the window already ran. The reload leg distinguishes the
 *    two states per save ([iosSimulatorUnreachable]).
 *
 * Real adb serials get no rows: a disconnected device is display-pruned by [reconcileDeviceSelection] and
 * dropped from the plan by [effectiveReloadSelection]; re-plugging it brings it back.
 */
internal fun offlineSelectedTargets(
  selectedSerials: Collection<String>,
  visibleSerials: Collection<String>,
): List<OfflineTarget> {
  val desktopShown = visibleSerials.any { isDesktopPseudoSerial(it) }
  val shownIosUdids = visibleSerials.mapNotNullTo(HashSet()) { iosPseudoUdidOrNull(it) }
  // LinkedHashMap: stable render order, and a selection naming the same target twice (two spellings) yields one
  // row rather than two rows fighting over one checkbox.
  val offline = LinkedHashMap<String, OfflineTarget>()
  for (raw in selectedSerials) {
    val serial = raw.trim()
    val iosUdid = iosPseudoUdidOrNull(serial)
    when {
      isDesktopPseudoSerial(serial) ->
        if (!desktopShown) offline[DESKTOP_DEVICE_SERIAL] = desktopOfflineTarget()
      iosUdid != null ->
        if (iosUdid !in shownIosUdids) offline[IOS_SERIAL_PREFIX + iosUdid] = iosOfflineTarget(iosUdid)
    }
  }
  return offline.values.toList()
}

private fun desktopOfflineTarget(): OfflineTarget = OfflineTarget(
  serial = DESKTOP_DEVICE_SERIAL,
  rowLabel = DESKTOP_OFFLINE_LABEL,
  chipLabel = DESKTOP_OFFLINE_LABEL,
  tooltip = "$DESKTOP_DEVICE_SERIAL is selected but its app is not running, so saves skip the Desktop " +
    "leg. Launch the desktop app to include it again, or un-tick it in the device popup to stop " +
    "targeting Desktop.",
)

/**
 * The offline row for one simulator. The tooltip offers both exits (boot it, or un-tick it) because this window
 * cannot tell a shut-down simulator from a deleted one without spawning `xcrun` (see [offlineSelectedTargets]).
 */
private fun iosOfflineTarget(udid: String): OfflineTarget = OfflineTarget(
  serial = IOS_SERIAL_PREFIX + udid,
  rowLabel = "iOS Simulator $udid (not booted)",
  // The leading UDID group tells two selected simulators apart at a glance and is how the reload log's full UDID
  // starts.
  chipLabel = "iOS ${udid.substringBefore('-')} (not booted)",
  tooltip = "$IOS_SERIAL_PREFIX$udid is selected but NOT booted, so saves skip the iOS leg. Boot the " +
    "simulator to include it again, or un-tick it in the device popup to stop targeting iOS — " +
    "un-ticking is also the answer if this simulator no longer exists.",
)

/**
 * Colour family of a status line. The tool window maps these to `JBColor`s; keeping the mapping out of
 * [statusPresentation] lets the presentation be tested without Swing.
 */
internal enum class StatusTone { IDLE, PENDING, WATCHING, PREPARING, RELOADING }

/** What the tool window's top-bar status label says, and in which colour family. */
internal data class StatusPresentation(val text: String, val tone: StatusTone)

/**
 * What the status label says for each state. It never says ERROR.
 *
 * A failed reload is usually recoverable (a compile error, a closed socket, an app that is not launched yet),
 * and a red `ERROR` label reads as something badly wrong and stays on screen after the condition has passed.
 * [HotSwanService.isArmedForReload] accepts `ERROR` so the next save reloads normally: the service is watching
 * in this state, so the label says so, and when the app is not running the shared branch says
 * "READY, Please run your app", which is often the actual remedy. The failure itself stays a red line in the log.
 *
 * The vocabulary is getting ready ([StatusTone.PREPARING] / [StatusTone.PENDING]), reloading
 * ([StatusTone.RELOADING]), watching ([StatusTone.WATCHING]), and `IDLE` for a stopped session. `PREPARING` and
 * `COMPILING` stay distinct because they are the two slowest steps of a first reload, and the difference says
 * which one is being waited on.
 */
internal fun statusPresentation(
  state: ReloadState,
  isWarmingUp: Boolean,
  isDeviceConnected: Boolean,
): StatusPresentation = when (state) {
  ReloadState.IDLE -> StatusPresentation("IDLE", StatusTone.IDLE)
      // ERROR shares this branch on purpose (see the KDoc): both are armed states, so both are "watching".
  ReloadState.WATCHING, ReloadState.ERROR -> when {
    isWarmingUp -> StatusPresentation("WARMING UP...", StatusTone.PENDING)
    isDeviceConnected -> StatusPresentation("WATCHING", StatusTone.WATCHING)
    else -> StatusPresentation("READY, Please run your app", StatusTone.PENDING)
  }
  ReloadState.PREPARING -> StatusPresentation("PREPARING...", StatusTone.PREPARING)
  ReloadState.COMPILING -> StatusPresentation("COMPILING...", StatusTone.PENDING)
  ReloadState.RELOADING -> StatusPresentation("HOT RELOADING...", StatusTone.RELOADING)
}
