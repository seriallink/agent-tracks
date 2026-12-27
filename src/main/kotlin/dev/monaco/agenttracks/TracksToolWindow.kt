package dev.monaco.agenttracks

import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.actionSystem.toolbarLayout.ToolbarLayoutStrategy
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.Font
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDate
import javax.swing.JCheckBoxMenuItem
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.Timer
import javax.swing.event.DocumentEvent
import javax.swing.DefaultComboBoxModel
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

private enum class TrackColumn(val id: String, val title: String, val preferredWidth: Int, val hideable: Boolean = true) {
    TRACK("track", "Track", 100, hideable = false),
    OWNER("owner", "Owner", 105),
    STATUS("status", "Status", 115),
    REASON("reason", "Reason", 260),
    NOW("now", "Now", 220),
    CONFLICTS("conflicts", "Conflicts", 150),
    UPDATED("updated", "Updated", 110),
    WORKTREES("worktrees", "Worktrees", 65),
    GOAL("goal", "Goal", 200);

    fun valueOf(t: AgentTrack, activity: TabActivity, conflicts: List<String>): String = when (this) {
        TRACK -> t.title
        OWNER -> AgentInfo.labelFor(t.owner)
        STATUS -> if (t.archived) {
            "Archived"
        } else if (t.waiting.isNotEmpty() && activity != TabActivity.WORKING) {
            "▲ Pending"
        } else if (t.blocked.isNotEmpty() && activity != TabActivity.WORKING && activity != TabActivity.NEEDS_ACTION) {
            "⊘ Blocked"
        } else {
            when (activity) {
                TabActivity.NEEDS_ACTION -> "▲ Pending"
                TabActivity.WORKING -> "● Working"
                TabActivity.BACKGROUND -> "◐ Background"
                TabActivity.UNREAD -> "● Unread"
                TabActivity.OPEN -> "● Idle"
                TabActivity.CLOSED -> when (t.status.lowercase()) {
                    "blocked" -> "○ Blocked"
                    else -> "○ Closed"
                }
            }
        }
        REASON -> if (t.archived) "" else t.reason(needsApproval = activity == TabActivity.NEEDS_ACTION)
        NOW -> t.now
        CONFLICTS -> if (conflicts.isEmpty()) "" else "⚠ " + conflicts.joinToString("; ")
        UPDATED -> t.updatedAt.take(16).replace("T", " ")
        WORKTREES -> t.worktrees.size.toString()
        GOAL -> t.goal
    }
}

class TracksToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val contentFactory = ContentFactory.getInstance()

        val tracksPanel = TracksPanel(project)
        val tracksContent = contentFactory.createContent(tracksPanel, "Tracks", false).apply {
            isCloseable = false
        }
        Disposer.register(tracksContent) { tracksPanel.dispose() }
        toolWindow.contentManager.addContent(tracksContent)

        val usagePanel = UsagePanel(project)
        val usageContent = contentFactory.createContent(usagePanel, "Usage", false).apply {
            isCloseable = false
        }
        Disposer.register(usageContent) { usagePanel.dispose() }
        toolWindow.contentManager.addContent(usageContent)
    }
}

private class TracksTableModel(initialHidden: Set<String>) : AbstractTableModel() {
    var hiddenIds: MutableSet<String> = initialHidden.toMutableSet()
    var visibleColumns: List<TrackColumn> = computeVisible()
        private set

    var trackActivities: Map<String, TabActivity> = emptyMap()

    fun activityFor(t: AgentTrack): TabActivity =
        trackActivities["${t.track}|${t.owner.lowercase()}"] ?: TabActivity.CLOSED

    var trackConflicts: Map<String, List<String>> = emptyMap()

    fun conflictsFor(t: AgentTrack): List<String> =
        if (t.archived) emptyList() else trackConflicts[t.track].orEmpty()

    var rows: List<AgentTrack> = emptyList()
        set(value) {
            field = value
            fireTableDataChanged()
        }

    private fun computeVisible(): List<TrackColumn> =
        TrackColumn.entries.filter { !it.hideable || it.id !in hiddenIds }

    fun setColumnVisible(col: TrackColumn, visible: Boolean) {
        if (!col.hideable) return
        if (visible) hiddenIds.remove(col.id) else hiddenIds.add(col.id)
        visibleColumns = computeVisible()
        fireTableStructureChanged()
    }

    fun isColumnVisible(col: TrackColumn): Boolean = !col.hideable || col.id !in hiddenIds

    override fun getRowCount(): Int = rows.size
    override fun getColumnCount(): Int = visibleColumns.size
    override fun getColumnName(column: Int): String = visibleColumns[column].title

    override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
        val t = rows[rowIndex]
        return visibleColumns[columnIndex].valueOf(t, activityFor(t), conflictsFor(t))
    }
}

private class TracksPanel(private val project: Project) : JPanel(BorderLayout()) {
    private val hiddenColsKey = "dev.monaco.agenttracks.hiddenColumns"
    private val service = TrackService.getInstance(project)
    private val model = TracksTableModel(loadHiddenColumns())
    private val table = JBTable(model)
    private val statusLabel = JBLabel(" ")
    private val searchField = SearchTextField(false)
    private var showArchived = false
    private var allTracks: List<AgentTrack> = emptyList()
    private var unsubscribe: (() -> Unit)? = null
    private var toolbarComponentRef: JComponent? = null
    private val lastAutoRenameMs = mutableMapOf<String, Long>()
    private var loadedStamp: Any? = null
    private var changedFiles: Map<String, Set<String>> = emptyMap()

    private fun loadHiddenColumns(): Set<String> =
        PropertiesComponent.getInstance()
            .getValue(hiddenColsKey, "")
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

    private fun saveHiddenColumns() {
        PropertiesComponent.getInstance()
            .setValue(hiddenColsKey, model.hiddenIds.joinToString(","))
    }

    init {
        border = JBUI.Borders.empty(2)

        val actionGroup = DefaultActionGroup().apply {
            add(iconAction("Refresh", "Reload tracks from disk", AllIcons.Actions.Refresh) { reload() })
            add(iconAction("New Track", "Create a new track file in .agents/tracks/", AllIcons.General.Add) { createNewTrack() })
            add(iconAction("Import Tabs", "Import the active agent tab or all open agent tabs as track files", AllIcons.Actions.Download) {
                showImportPopup(toolbarComponentRef ?: this@TracksPanel, 0, (toolbarComponentRef?.height ?: 24))
            })
            addSeparator()
            add(iconAction("Open Agent Tab", "Focus or open the current owner's tab for the selected track", AllIcons.Actions.MenuOpen) {
                selectedTrack()?.let { focusTrack(it) }
            })
            add(iconAction("Switch Agent", "Assign another agent as owner, copy /track take and focus/open its tab", AllIcons.Actions.SwapPanels) {
                selectedTrack()?.let { switchOwner(it) }
            })
            add(iconAction("Reload Session", "Have the selected track's open session read its track and the rules again", AllIcons.Actions.ForceRefresh) {
                selectedTrack()?.let { statusLabel.text = TabNavigator.reloadSession(project, it) }
            })
            val linkIcon = IconLoader.getIcon("/icons/linkTab.svg", TracksPanel::class.java)
            add(iconAction("Link to Active Editor Tab", "Bind the selected track to the currently focused agent tab", linkIcon) {
                selectedTrack()?.let { linkToActiveTab(it) }
            })
            add(iconAction("Open Track File (.md)", "Open the selected track's markdown file in the editor", AllIcons.FileTypes.Text) {
                selectedTrack()?.let { TabNavigator.openTrackFile(project, it) }
            })
            add(iconAction("Rename Track", "Rename the selected track and its markdown file", AllIcons.Actions.Edit) {
                selectedTrack()?.let { if (!it.archived) renameTrack(it) }
            })
            add(iconAction("Archive / Restore", "Archive the selected track (or restore if archived)", AllIcons.Actions.MoveTo2) {
                selectedTrack()?.let { if (it.archived) restoreTrack(it) else archiveTrack(it) }
            })
            addSeparator()
            add(object : ToggleAction("Show Archived", "Include archived tracks from .agents/tracks/archive/", AllIcons.Vcs.History), DumbAware {
                override fun isSelected(e: AnActionEvent): Boolean = showArchived
                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    showArchived = state
                    reload()
                }
            })
            add(iconAction("Columns", "Show or hide table columns", AllIcons.General.GearPlain) {
                showColumnsPopup(toolbarComponentRef ?: this@TracksPanel, 0, (toolbarComponentRef?.height ?: 24))
            })
            val updateIcon = IconLoader.getIcon("/icons/updatePlugin.svg", TracksPanel::class.java)
            add(iconAction("Update Plugin", "Install latest local build of Agent Tracks in 1 click", updateIcon) {
                PluginSelfUpdater.checkAndInstall(project, this@TracksPanel) { msg ->
                    statusLabel.text = msg
                }
            })
            add(iconAction("Diagnostics", "Inspect detected agent tabs and ToolWindows", AllIcons.General.InspectionsEye) { showDiagnostics() })
        }

        val toolbar = ActionManager.getInstance()
            .createActionToolbar(ActionPlaces.TOOLWINDOW_CONTENT, actionGroup, true)
        toolbar.layoutStrategy = ToolbarLayoutStrategy.WRAP_STRATEGY
        toolbar.targetComponent = this
        toolbarComponentRef = toolbar.component

        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        table.autoCreateRowSorter = true
        table.rowHeight = JBUI.scale(28)
        table.setShowGrid(false)
        table.intercellSpacing = Dimension(0, 0)
        table.tableHeader.preferredSize = Dimension(table.tableHeader.preferredSize.width, JBUI.scale(28))
        table.setDefaultRenderer(Any::class.java, TrackCellRenderer(project, model))
        applyColumnWidths()

        table.tableHeader.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) = maybeShowColumns(e)
            override fun mouseReleased(e: MouseEvent) = maybeShowColumns(e)
            private fun maybeShowColumns(e: MouseEvent) {
                if (e.isPopupTrigger) showColumnsPopup(e.component, e.x, e.y)
            }
        })

        table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && e.button == MouseEvent.BUTTON1) {
                    selectedTrack()?.let { focusTrack(it) }
                }
            }

            override fun mousePressed(e: MouseEvent) = maybeShowPopup(e)
            override fun mouseReleased(e: MouseEvent) = maybeShowPopup(e)

            private fun maybeShowPopup(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val row = table.rowAtPoint(e.point)
                if (row >= 0) table.setRowSelectionInterval(row, row)
                val track = selectedTrack() ?: return
                buildContextMenu(track).show(e.component, e.x, e.y)
            }
        })

        searchField.textEditor.emptyText.text = "Filter (name, owner, action, working, unread, open, closed)..."
        searchField.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = applyFilter()
        })

        val headerPanel = JPanel(BorderLayout()).apply {
            add(toolbar.component, BorderLayout.NORTH)
            add(searchField, BorderLayout.SOUTH)
        }

        statusLabel.border = JBUI.Borders.empty(4, 4, 2, 4)

        add(headerPanel, BorderLayout.NORTH)
        add(JBScrollPane(table), BorderLayout.CENTER)
        add(statusLabel, BorderLayout.SOUTH)

        val tabConn = project.messageBus.connect()
        tabConn.subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun fileOpened(source: FileEditorManager, file: VirtualFile) {
                ApplicationManager.getApplication().invokeLater { refreshOpenIndicators() }
            }

            override fun fileClosed(source: FileEditorManager, file: VirtualFile) {
                ApplicationManager.getApplication().invokeLater { refreshOpenIndicators() }
            }
        })

        val pollTimer = Timer(2000) {
            // Other sessions write the track files, and the VFS may notice that only when the IDE regains focus.
            if (service.tracksStamp() != loadedStamp) reload() else refreshOpenIndicators(onlyIfChanged = true)
        }.apply {
            isRepeats = true
            start()
        }

        val conflictTimer = Timer(60_000) { readChangedFiles() }.apply {
            initialDelay = 1_000
            start()
        }

        val trackUnsub = service.addListener {
            ApplicationManager.getApplication().invokeLater { reload() }
        }
        unsubscribe = {
            pollTimer.stop()
            conflictTimer.stop()
            trackUnsub()
            tabConn.disconnect()
        }
        reload()
    }

    private fun computeActivities(): Map<String, TabActivity> =
        allTracks.mapNotNull { t ->
            if (t.archived) return@mapNotNull null
            val openTab = TabNavigator.findOpenTab(project, t) ?: return@mapNotNull null
            // Keep session.url and session.air_id persisted whenever an open tab matches a track
            val needsUrl = t.session.url.isBlank() && openTab.url.isNotBlank()
            val needsAirId = t.session.airId.isBlank() && openTab.localSessionId.isNotBlank()
            if (needsUrl || needsAirId) {
                runCatching {
                    TrackParser.updateSessionUrl(
                        t.file,
                        t.owner,
                        if (needsUrl) openTab.url else t.session.url,
                        if (needsAirId) openTab.localSessionId else null,
                    )
                }
            }
            // Automatically restore track title if an Air or Claude tab renamed itself away from track.title
            if (!openTab.title.equals(t.title, ignoreCase = false)) {
                val now = System.currentTimeMillis()
                val key = openTab.localSessionId.ifBlank { openTab.url }
                val last = lastAutoRenameMs[key] ?: 0L
                if (now - last > 10_000L) {
                    lastAutoRenameMs[key] = now
                    if (openTab.agent == "claude") {
                        TabNavigator.renameClaudeTab(project, openTab.file, t.title)
                    } else if (openTab.agent in setOf("codex", "antigravity", "copilot", "air")) {
                        TabNavigator.renameAirSessionIfSupported(project, openTab.file, t.title)
                    }
                }
            }
            "${t.track}|${t.owner.lowercase()}" to openTab.activity
        }.toMap()

    /** Reads the worktrees with git in the background, then updates the Conflicts column if it changed. */
    private fun readChangedFiles() {
        val tracks = allTracks
        ApplicationManager.getApplication().executeOnPooledThread {
            val files = TrackConflicts.readChangedFiles(tracks)
            ApplicationManager.getApplication().invokeLater {
                changedFiles = files
                val next = TrackConflicts.find(allTracks, files)
                if (next != model.trackConflicts) {
                    model.trackConflicts = next
                    applyFilter()
                }
            }
        }
    }

    private fun refreshOpenIndicators(onlyIfChanged: Boolean = false) {
        val next = computeActivities()
        if (onlyIfChanged && next == model.trackActivities) return
        model.trackActivities = next
        applyFilter()
    }

    fun dispose() {
        unsubscribe?.invoke()
        unsubscribe = null
    }

    private fun applyColumnWidths() {
        model.visibleColumns.forEachIndexed { idx, col ->
            if (idx < table.columnModel.columnCount) {
                table.columnModel.getColumn(idx).preferredWidth = col.preferredWidth
            }
        }
    }

    private fun showColumnsPopup(invoker: java.awt.Component, x: Int, y: Int) {
        val menu = JPopupMenu()
        for (col in TrackColumn.entries) {
            if (!col.hideable) continue
            val item = JCheckBoxMenuItem(col.title, model.isColumnVisible(col))
            item.addActionListener {
                model.setColumnVisible(col, item.isSelected)
                saveHiddenColumns()
                applyColumnWidths()
            }
            menu.add(item)
        }
        menu.show(invoker, x, y)
    }

    private fun iconAction(text: String, desc: String, icon: javax.swing.Icon, run: () -> Unit): AnAction =
        object : DumbAwareAction(text, desc, icon) {
            override fun actionPerformed(e: AnActionEvent) = run()
        }

    private fun selectedTrack(): AgentTrack? {
        val viewRow = table.selectedRow
        if (viewRow < 0) return null
        val modelRow = table.convertRowIndexToModel(viewRow)
        return model.rows.getOrNull(modelRow)
    }

    private fun reload() {
        val dir = service.resolveTracksDir()
        loadedStamp = service.tracksStamp()
        allTracks = service.loadTracks(includeArchived = showArchived)
        model.trackActivities = computeActivities()
        model.trackConflicts = TrackConflicts.find(allTracks, changedFiles)
        applyFilter()
        val pathText = dir?.toString()?.replace("\\", "/") ?: "(no project path)"
        statusLabel.text = "${model.rows.size}/${allTracks.size} track(s) in $pathText"
    }

    private fun applyFilter() {
        val q = searchField.text.trim().lowercase()
        val selected = selectedTrack()?.file
        model.rows = if (q.isEmpty()) {
            allTracks
        } else {
            allTracks.filter { t ->
                val act = model.activityFor(t)
                val stateTag = when {
                    t.archived -> "archived"
                    act == TabActivity.NEEDS_ACTION -> "open action waiting needs-input pending"
                    act == TabActivity.UNREAD -> "open unread"
                    act == TabActivity.WORKING -> "open working processing"
                    act == TabActivity.BACKGROUND -> "open background working"
                    act == TabActivity.OPEN -> "open"
                    else -> "closed"
                }
                val hay = listOf(
                    t.track,
                    t.title,
                    t.owner,
                    AgentInfo.labelFor(t.owner),
                    t.status,
                    stateTag,
                    t.goal,
                    t.now,
                    if (t.blocked.isEmpty()) "" else "blocked ${t.blocked} ${t.blockedOn}",
                    if (t.waiting.isEmpty()) "" else "waiting pending ${t.waiting}",
                    t.claims.joinToString(" "),
                    if (model.conflictsFor(t).isEmpty()) "" else "conflict",
                    t.worktrees.joinToString(" ") { "${it.branch} ${it.path} ${it.pr}" },
                ).joinToString(" ").lowercase()
                hay.contains(q)
            }
        }
        // New rows clear the selection, and they can arrive at any moment.
        val row = model.rows.indexOfFirst { it.file == selected }
        if (selected != null && row >= 0) {
            val viewRow = table.convertRowIndexToView(row)
            table.setRowSelectionInterval(viewRow, viewRow)
        }
    }

    private fun showImportPopup(invoker: java.awt.Component, x: Int, y: Int) {
        val group = DefaultActionGroup().apply {
            add(iconAction("Import Active Editor Tab", "Import only the currently focused agent tab", AllIcons.Actions.Download) {
                importActiveTab()
            })
            add(iconAction("Import All Open Tabs", "Import all open Claude & Air tabs without track files", AllIcons.Actions.Install) {
                importTabs()
            })
        }
        ActionManager.getInstance()
            .createActionPopupMenu(ActionPlaces.TOOLWINDOW_POPUP, group)
            .component
            .show(invoker, x, y)
    }

    private fun importActiveTab() {
        val dir = service.resolveTracksDir() ?: return
        val fem = FileEditorManager.getInstance(project)
        val vf = fem.selectedFiles.firstOrNull()
        if (vf == null) {
            statusLabel.text = "No active editor tab to import."
            return
        }
        val agent = TabNavigator.detectAgent(vf)
        if (agent == null) {
            statusLabel.text = "Active tab '${vf.presentableName}' is not an agent session."
            return
        }
        val rawTitle = vf.presentableName.trim().ifEmpty { vf.name.trim() }
        val cleanDefault = rawTitle.replace(TabNavigator.HANDOFF_TITLE_RE, "").trim().ifEmpty { rawTitle }
        val defaultSlug = TrackParser.slugify(cleanDefault)
        val finalTitle = if (defaultSlug.isBlank() || TabNavigator.isDefaultUntitledSlug(defaultSlug)) {
            Messages.showInputDialog(
                project,
                "Track name for this ${AgentInfo.labelFor(agent)} tab:",
                "Import Active Agent Tab",
                Messages.getQuestionIcon(),
                "",
                null,
            )?.trim().orEmpty()
        } else {
            cleanDefault
        }
        if (finalTitle.isBlank()) return

        val created = TabNavigator.importSingleTab(dir, vf, agent, finalTitle)
        reload()
        statusLabel.text = if (created != null) {
            "Imported track '$finalTitle' (${AgentInfo.labelFor(agent)}) from active tab."
        } else {
            "Track '$finalTitle' already exists — use 'Link to Active Editor Tab' to bind it."
        }
    }

    private fun importTabs() {
        val dir = service.resolveTracksDir() ?: return
        val count = TabNavigator.importOpenTabs(project, dir)
        reload()
        statusLabel.text = if (count > 0) {
            "Imported $count track(s) from open Claude/Air tabs."
        } else {
            "All open Claude/Air tabs already have track files."
        }
    }

    private fun focusTrack(listed: AgentTrack) {
        // The listed copy can predate the session URL written right after New Track opened the tab.
        val track = runCatching { TrackParser.parse(listed.file) }.getOrNull() ?: listed
        val msg = TabNavigator.focusOrOpenForTrack(project, track, onAsyncResult = { result ->
            statusLabel.text = result
            refreshOpenIndicators()
        })
        if (msg.contains("not linked yet")) {
            val ownerLabel = AgentInfo.labelFor(track.owner)
            val dialog = ContinueTrackDialog(
                project,
                "Start New Session",
                "No existing $ownerLabel session found for '${track.title}'. Start a new one?",
                track.owner,
                canChooseAgent = false,
            )
            if (dialog.showAndGet()) {
                statusLabel.text = TabNavigator.focusOrOpenForTrack(
                    project,
                    track,
                    runHandoffIfNew = true,
                    model = dialog.agent.model,
                )
                refreshOpenIndicators()
                return
            }
        }
        statusLabel.text = msg
        refreshOpenIndicators()
    }

    private fun switchOwner(track: AgentTrack) {
        val dialog = ContinueTrackDialog(
            project,
            "Switch Agent",
            "Who continues '${track.title}'?",
            track.owner,
            canChooseAgent = true,
            hasOpenSession = { TabNavigator.findOpenTab(project, track, it) != null },
        )
        if (!dialog.showAndGet()) return

        val agentId = dialog.agent.owner
        val contextFile = SessionContextExtractor.exportContextForSwitch(project.basePath, track, track.owner, agentId)
        val targetOpenTab = TabNavigator.findOpenTab(project, track, agentId)
        TrackParser.updateOwner(
            file = track.file,
            newOwner = agentId,
            sessionUrl = targetOpenTab?.url ?: "",
            airId = targetOpenTab?.localSessionId ?: "",
        )
        val cmd = "/track take ${track.track}"
        TabNavigator.copyToClipboard(cmd)
        reload()
        val updated = model.rows.firstOrNull { it.track == track.track }
        val navMsg = if (updated != null && agentId != "none") {
            TabNavigator.closeOtherAgentTabsForTrack(project, updated)
            TabNavigator.focusOrOpenForTrack(
                project,
                updated,
                runHandoffIfNew = true,
                contextFile = contextFile,
                model = dialog.agent.model,
            )
        } else {
            "Owner set to ${AgentInfo.labelFor(agentId)}."
        }
        val ctxNote = if (contextFile != null) " (exported context)" else ""
        statusLabel.text = "$navMsg$ctxNote | Copied: $cmd"
    }

    private fun createNewTrack() {
        val dialog = NewTrackDialog(project)
        if (!dialog.showAndGet()) return
        val dir = service.resolveTracksDir() ?: return
        val created = TrackParser.createTrack(dir, dialog.trackTitle, dialog.selectedOwner, dialog.goal)
        reload()
        val track = runCatching { TrackParser.parse(created) }.getOrNull() ?: return
        if (track.owner != "none") {
            statusLabel.text = TabNavigator.focusOrOpenForTrack(
                project,
                track,
                runHandoffIfNew = true,
                verb = "new",
                model = dialog.selectedModel,
            )
            refreshOpenIndicators()
        } else {
            TabNavigator.openTrackFile(project, track)
        }
    }

    private fun buildContextMenu(track: AgentTrack): JPopupMenu {
        val group = DefaultActionGroup().apply {
            add(iconAction("Focus / Open ${AgentInfo.labelFor(track.owner)} Tab", "", AllIcons.Actions.MenuOpen) {
                focusTrack(track)
            })
            add(iconAction("Switch Agent...", "", AllIcons.Actions.SwapPanels) {
                switchOwner(track)
            })
            add(iconAction("Reload Session", "", AllIcons.Actions.ForceRefresh) {
                statusLabel.text = TabNavigator.reloadSession(project, track)
            })
            if (track.waiting.isNotEmpty()) {
                add(iconAction("Clear Pending", "", AllIcons.Actions.Checked) {
                    TrackParser.clearWaiting(track.file)
                    reload()
                })
            }
            if (track.blocked.isNotEmpty()) {
                add(iconAction("Clear Blocked", "", AllIcons.Actions.Checked) {
                    TrackParser.clearBlocked(track.file)
                    reload()
                })
            }
            val linkIcon = IconLoader.getIcon("/icons/linkTab.svg", TracksPanel::class.java)
            add(iconAction("Link to Active Editor Tab", "", linkIcon) {
                linkToActiveTab(track)
            })
            add(iconAction("Close Other Agent Tabs for '${track.title}'", "", AllIcons.Actions.Close) {
                val n = TabNavigator.closeOtherAgentTabsForTrack(project, track)
                statusLabel.text = "Closed $n inactive agent tab(s) for '${track.title}'."
            })
            addSeparator()
            add(iconAction("Copy '/track save ${track.track}'", "", AllIcons.Actions.Copy) {
                TabNavigator.copyToClipboard("/track save ${track.track}")
                statusLabel.text = "Copied '/track save ${track.track}'"
            })
            add(iconAction("Copy '/track take ${track.track}'", "", AllIcons.Actions.Copy) {
                TabNavigator.copyToClipboard("/track take ${track.track}")
                statusLabel.text = "Copied '/track take ${track.track}'"
            })
            addSeparator()
            add(iconAction("Open Track File (.md)", "", AllIcons.FileTypes.Text) {
                TabNavigator.openTrackFile(project, track)
            })
            if (track.archived) {
                add(iconAction("Restore Track", "", AllIcons.Actions.Undo) {
                    restoreTrack(track)
                })
            } else {
                add(iconAction("Rename Track...", "", AllIcons.Actions.Edit) {
                    renameTrack(track)
                })
                add(iconAction("Archive Track", "", AllIcons.Actions.MoveTo2) {
                    archiveTrack(track)
                })
            }
            add(iconAction("Delete Track...", "", AllIcons.Actions.GC) {
                deleteTrack(track)
            })
        }
        return ActionManager.getInstance()
            .createActionPopupMenu(ActionPlaces.TOOLWINDOW_POPUP, group)
            .component
    }

    private fun restoreTrack(track: AgentTrack) {
        val dir = service.resolveTracksDir() ?: return
        val dest = dir.resolve("${track.track}.md")
        Files.move(track.file, dest, StandardCopyOption.REPLACE_EXISTING)
        reload()
        statusLabel.text = "Restored '${track.title}' from archive."
    }

    private fun linkToActiveTab(track: AgentTrack) {
        val vf = FileEditorManager.getInstance(project).selectedFiles.firstOrNull()
        if (vf == null) {
            statusLabel.text = "No active editor tab to link."
            return
        }
        val agent = TabNavigator.detectAgent(vf)
        if (agent == null) {
            statusLabel.text = "Active tab '${vf.presentableName}' is not an agent session."
            return
        }
        val localId = TabNavigator.extractLocalSessionId(vf)
        TrackParser.updateOwner(track.file, agent, vf.url, localId)
        reload()
        statusLabel.text = "Linked '${track.title}' to ${AgentInfo.labelFor(agent)} tab '${vf.presentableName}'."
    }

    private fun renameTrack(track: AgentTrack) {
        val newTitle = Messages.showInputDialog(
            project,
            "New title for track '${track.title}':",
            "Rename Track",
            Messages.getQuestionIcon(),
            track.title,
            null,
        )?.trim()
        if (newTitle.isNullOrBlank() || newTitle == track.title) return
        val target = TrackParser.renameTrack(track.file, newTitle)
        reload()
        val renamed = runCatching { TrackParser.parse(target) }.getOrNull()
        val session = when {
            renamed == null || renamed.owner == "none" -> ""
            TabNavigator.renameOpenSession(project, renamed, onTimeout = {
                statusLabel.text = "The tab of '$newTitle' is busy or did not load: run '/rename $newTitle' there."
            }) -> " Renaming its session too."
            else -> " Its session keeps the old name: no open tab."
        }
        statusLabel.text = "Renamed track to '$newTitle' (${target.fileName}).$session"
    }

    private fun archiveTrack(track: AgentTrack) {
        val dir = service.resolveTracksDir() ?: return
        val archiveDir = dir.resolve("archive")
        Files.createDirectories(archiveDir)
        val dest = archiveDir.resolve("${track.track}-${LocalDate.now()}.md")
        Files.move(track.file, dest, StandardCopyOption.REPLACE_EXISTING)
        reload()
        statusLabel.text = "Archived '${track.title}' to archive/${dest.fileName}."
    }

    private fun deleteTrack(track: AgentTrack) {
        val answer = Messages.showYesNoDialog(
            project,
            "Delete track file '${track.file.fileName}'? This does not close tabs or remove git worktrees.",
            "Delete Track",
            Messages.getWarningIcon(),
        )
        if (answer != Messages.YES) return
        Files.deleteIfExists(track.file)
        reload()
        statusLabel.text = "Deleted track '${track.title}'."
    }

    private fun showDiagnostics() {
        val text = TabNavigator.collectDiagnostics(project)
        DiagnosticsDialog(project, text).show()
    }
}

private class TrackCellRenderer(
    private val project: Project,
    private val model: TracksTableModel,
) : DefaultTableCellRenderer() {
    private val actionColor = JBColor(Color(0xC66900), Color(0xFFAB40))
    private val unreadColor = JBColor(Color(0x1976D2), Color(0x64B5F6))
    private val workingColor = JBColor(Color(0x2E7D32), Color(0x81C784))
    private val closedColor = JBColor.GRAY
    private val blockedColor = JBColor(Color(0xC62828), Color(0xEF5350))

    override fun getTableCellRendererComponent(
        table: JTable,
        value: Any?,
        isSelected: Boolean,
        hasFocus: Boolean,
        row: Int,
        column: Int,
    ): Component {
        val c = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
        val modelRow = table.convertRowIndexToModel(row)
        val track = model.rows.getOrNull(modelRow) ?: return c
        val col = model.visibleColumns.getOrNull(column) ?: return c
        val activity = model.activityFor(track)

        icon = if (col == TrackColumn.OWNER) AgentIcons.forAgent(track.owner, project) else null
        iconTextGap = JBUI.scale(6)
        border = JBUI.Borders.empty(0, 8)
        toolTipText = if (col in setOf(TrackColumn.REASON, TrackColumn.NOW, TrackColumn.CONFLICTS, TrackColumn.GOAL)) {
            value?.toString()?.ifBlank { null }
        } else {
            null
        }

        val needsYou = !track.archived && activity != TabActivity.WORKING &&
            (activity == TabActivity.NEEDS_ACTION || track.waiting.isNotEmpty())
        if (!isSelected) {
            foreground = when {
                track.archived -> closedColor
                col == TrackColumn.REASON -> if (needsYou || track.waiting.isNotEmpty()) actionColor else blockedColor
                col == TrackColumn.CONFLICTS -> actionColor
                needsYou && (col == TrackColumn.TRACK || col == TrackColumn.STATUS) -> actionColor
                track.blocked.isNotEmpty() && activity != TabActivity.WORKING && col == TrackColumn.STATUS -> blockedColor
                activity == TabActivity.UNREAD && col == TrackColumn.STATUS -> unreadColor
                activity in setOf(TabActivity.WORKING, TabActivity.BACKGROUND) && col == TrackColumn.STATUS -> workingColor
                activity == TabActivity.CLOSED && (col == TrackColumn.OWNER || col == TrackColumn.STATUS) -> closedColor
                else -> table.foreground
            }
        }
        font = if (needsYou && (col == TrackColumn.TRACK || col == TrackColumn.STATUS)) {
            table.font.deriveFont(Font.BOLD)
        } else {
            table.font
        }
        return c
    }
}

/** The agent and the model of the session about to start; the models follow the chosen agent. */
private class AgentFields(initialOwner: String, private val hasOpenSession: (String) -> Boolean = { false }) {
    private val defaultModel = AgentModel("", "Default")
    val ownerBox = ComboBox(AgentInfo.KNOWN.map { it.label }.toTypedArray())
    val modelBox = ComboBox<AgentModel>()

    val owner: String get() = AgentInfo.KNOWN.getOrNull(ownerBox.selectedIndex)?.id ?: "none"

    /** Null for the agent's own default. */
    val model: AgentModel? get() = (modelBox.selectedItem as? AgentModel)?.takeIf { it.id.isNotEmpty() }

    init {
        ownerBox.selectedIndex = AgentInfo.KNOWN.indexOfFirst { it.id.equals(initialOwner, ignoreCase = true) }.coerceAtLeast(0)
        ownerBox.addActionListener { loadModels() }
        loadModels()
    }

    private fun loadModels() {
        val agent = owner
        val hasSession = agent != "none" && hasOpenSession(agent)
        modelBox.model = DefaultComboBoxModel(arrayOf(defaultModel))
        modelBox.isEnabled = agent != "none" && !hasSession
        modelBox.toolTipText = when {
            agent == "none" -> null
            hasSession -> "This track already has an open session of this agent, which keeps its model"
            else -> "Loading models..."
        }
        if (!modelBox.isEnabled) return
        ApplicationManager.getApplication().executeOnPooledThread {
            val models = AgentModels.load(agent)
            // The dialog is modal, so the default modality would run this only after it closes.
            ApplicationManager.getApplication().invokeLater({
                if (agent != owner) return@invokeLater
                val chosen = modelBox.selectedItem
                modelBox.model = DefaultComboBoxModel((listOf(defaultModel) + models).toTypedArray())
                modelBox.selectedItem = chosen
                modelBox.toolTipText = if (models.isEmpty()) "Could not list the models of this agent" else null
            }, ModalityState.any())
        }
    }
}

/** Asks for the agent, unless [canChooseAgent] is false, and the model to continue a track with. */
private class ContinueTrackDialog(
    project: Project,
    dialogTitle: String,
    private val message: String,
    owner: String,
    canChooseAgent: Boolean,
    hasOpenSession: (String) -> Boolean = { false },
) : DialogWrapper(project) {
    val agent = AgentFields(owner, hasOpenSession)

    init {
        title = dialogTitle
        agent.ownerBox.isEnabled = canChooseAgent
        init()
    }

    override fun createCenterPanel(): JComponent = FormBuilder.createFormBuilder()
        .addComponent(JBLabel(message))
        .addLabeledComponent("Agent:", agent.ownerBox)
        .addLabeledComponent("Model:", agent.modelBox)
        .panel

    override fun getPreferredFocusedComponent(): JComponent =
        if (agent.ownerBox.isEnabled) agent.ownerBox else agent.modelBox
}

private class NewTrackDialog(project: Project) : DialogWrapper(project) {
    private val titleField = JBTextField()
    private val agent = AgentFields("claude")
    private val goalField = JBTextField()

    val selectedModel: AgentModel? get() = agent.model
    val trackTitle: String get() = titleField.text.trim()
    val selectedOwner: String get() = agent.owner
    val goal: String get() = goalField.text.trim()

    init {
        title = "New Agent Track"
        init()
    }

    override fun createCenterPanel(): JComponent = FormBuilder.createFormBuilder()
        .addLabeledComponent("Title (e.g. Features):", titleField)
        .addLabeledComponent("Initial owner:", agent.ownerBox)
        .addLabeledComponent("Model:", agent.modelBox)
        .addLabeledComponent("Goal (or let the agent ask):", goalField)
        .panel.apply { preferredSize = Dimension(440, 155) }

    override fun getPreferredFocusedComponent(): JComponent = titleField
}

private class DiagnosticsDialog(project: Project, private val report: String) : DialogWrapper(project) {
    init {
        title = "Agent Tracks - Runtime Diagnostics"
        setOKButtonText("Copy & Close")
        init()
    }

    override fun createCenterPanel(): JComponent {
        val area = JBTextArea(report).apply {
            isEditable = false
            lineWrap = false
        }
        return JBScrollPane(area).apply {
            preferredSize = Dimension(760, 480)
        }
    }

    override fun doOKAction() {
        TabNavigator.copyToClipboard(report)
        super.doOKAction()
    }
}
