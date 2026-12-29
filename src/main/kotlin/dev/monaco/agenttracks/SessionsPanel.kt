package dev.monaco.agenttracks

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.IconLoader
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Files
import java.nio.file.Paths
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.Icon
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.Timer
import javax.swing.event.DocumentEvent
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

/** Lists the sessions the agents keep for this workspace and the track each one belongs to, if any. */
internal class SessionsPanel(private val project: Project) : JPanel(BorderLayout()) {
    private class Row(val session: AgentSession, val track: AgentTrack?)

    private val service = TrackService.getInstance(project)
    private val model = Model()
    private val table = JBTable(model)
    private val statusLabel = JBLabel("Loading sessions...")
    private val searchField = SearchTextField(false)
    private val loading = AtomicBoolean(false)
    private val refreshTimer: Timer
    private var showAutomatic = false
    private var all: List<Row> = emptyList()

    /** Air's ids of the sessions it opened, by the agent's session id. */
    private var airLocalIds: Map<String, String> = emptyMap()

    init {
        border = JBUI.Borders.empty(2)
        val actions = DefaultActionGroup().apply {
            add(action("Make Track", "Create a track for the selected session", AllIcons.General.Add) { makeTrack() })
            add(action("Link to Track", "Tie the selected session to an existing track", IconLoader.getIcon("/icons/linkTab.svg", SessionsPanel::class.java)) { linkToTrack() })
            add(action("Open Session", "Open the selected session in a tab", AllIcons.Actions.MenuOpen) { openSelected() })
            addSeparator()
            add(object : ToggleAction("Show Automatic Sessions", "Include runs no one opened, such as reviews", AllIcons.Actions.Show), DumbAware {
                override fun isSelected(e: AnActionEvent): Boolean = showAutomatic
                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    showAutomatic = state
                    applyFilter()
                }
            })
        }
        val toolbar = ActionManager.getInstance().createActionToolbar(ActionPlaces.TOOLWINDOW_CONTENT, actions, true)
        toolbar.targetComponent = this

        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        table.autoCreateRowSorter = true
        table.rowHeight = JBUI.scale(28)
        table.setShowGrid(false)
        table.intercellSpacing = Dimension(0, 0)
        table.tableHeader.preferredSize = Dimension(table.tableHeader.preferredSize.width, JBUI.scale(28))
        table.setDefaultRenderer(Any::class.java, Renderer())
        listOf(260, 90, 110, 120).forEachIndexed { i, width -> table.columnModel.getColumn(i).preferredWidth = width }
        table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && e.button == MouseEvent.BUTTON1) openSelected()
            }

            override fun mousePressed(e: MouseEvent) = popup(e)
            override fun mouseReleased(e: MouseEvent) = popup(e)

            private fun popup(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val row = table.rowAtPoint(e.point)
                if (row < 0) return
                table.setRowSelectionInterval(row, row)
                ActionManager.getInstance().createActionPopupMenu(ActionPlaces.TOOLWINDOW_POPUP, actions).component
                    .show(e.component, e.x, e.y)
            }
        })

        searchField.textEditor.emptyText.text = "Filter (name, agent, track, untracked)..."
        searchField.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = applyFilter()
        })
        statusLabel.border = JBUI.Borders.empty(4, 4, 2, 4)
        add(JPanel(BorderLayout()).apply {
            add(toolbar.component, BorderLayout.NORTH)
            add(searchField, BorderLayout.SOUTH)
        }, BorderLayout.NORTH)
        add(JBScrollPane(table), BorderLayout.CENTER)
        add(statusLabel, BorderLayout.SOUTH)

        refreshTimer = Timer(15_000) { if (isShowing) reload() }.apply { start() }
        reload()
    }

    fun dispose() = refreshTimer.stop()

    private fun action(text: String, description: String, icon: Icon, run: () -> Unit): AnAction =
        object : DumbAwareAction(text, description, icon) {
            override fun actionPerformed(e: AnActionEvent) = run()
        }

    private fun reload() {
        // The folder that holds .agents is the workspace, whether it is the project or its parent.
        val scope = service.resolveTracksDir()?.parent?.parent ?: return
        if (!loading.compareAndSet(false, true)) return
        ApplicationManager.getApplication().executeOnPooledThread {
            val result = runCatching {
                Triple(
                    SessionCatalog.list(scope),
                    SessionCatalog.airLocalIds(Paths.get(PathManager.getConfigPath(), "air")),
                    service.loadTracks(),
                )
            }
            ApplicationManager.getApplication().invokeLater {
                loading.set(false)
                if (project.isDisposed) return@invokeLater
                val (sessions, air, tracks) = result.getOrElse {
                    statusLabel.text = "Could not read the sessions: ${it.message}"
                    return@invokeLater
                }
                airLocalIds = air
                val linked = TabNavigator.linkedSessionIds(project, tracks, air)
                all = sessions.map { Row(it, SessionCatalog.trackOf(it, tracks, linked)) }
                applyFilter()
            }
        }
    }

    private fun applyFilter() {
        val query = searchField.text.trim().lowercase()
        val selected = selectedRow()?.session?.id
        val visible = all.filter { showAutomatic || !it.session.automatic }
        model.rows = visible.filter { row ->
            query.isEmpty() || listOf(
                row.session.title,
                AgentInfo.labelFor(row.session.agent),
                row.track?.title ?: "untracked",
                if (row.session.automatic) "automatic" else "",
            ).joinToString(" ").lowercase().contains(query)
        }
        val index = model.rows.indexOfFirst { it.session.id == selected }
        if (index >= 0) table.convertRowIndexToView(index).let { table.setRowSelectionInterval(it, it) }
        statusLabel.text = "${model.rows.size} session(s), ${visible.count { it.track == null }} without a track"
    }

    private fun selectedRow(): Row? {
        val viewRow = table.selectedRow
        return if (viewRow < 0) null else model.rows.getOrNull(table.convertRowIndexToModel(viewRow))
    }

    private fun selectedOrHint(): Row? = selectedRow() ?: null.also { statusLabel.text = "Select a session first." }

    private fun openSelected() {
        val session = selectedOrHint()?.session ?: return
        statusLabel.text = TabNavigator.openSession(project, session, airLocalIds[session.id]) { statusLabel.text = it }
    }

    private fun makeTrack() {
        val row = selectedOrHint() ?: return
        val session = row.session
        row.track?.let {
            statusLabel.text = "This session already belongs to the track '${it.title}'."
            return
        }
        // A first prompt is not a name; only a title the session was given is suggested.
        val suggestion = session.title.takeIf { it.length <= 40 && !it.startsWith("/") && !it.startsWith("(") }.orEmpty()
        val title = Messages.showInputDialog(
            project,
            "Name of the track for this session:",
            "Make Track",
            Messages.getQuestionIcon(),
            suggestion,
            null,
        )?.trim()
        if (title.isNullOrBlank()) return
        val dir = service.resolveTracksDir() ?: return
        if (Files.exists(dir.resolve("${TrackParser.slugify(title)}.md"))) {
            Messages.showErrorDialog(project, "A track named '$title' already exists. Use Link to Track to tie this session to it.", "Make Track")
            return
        }
        val file = TrackParser.createTrack(dir, title, session.agent, "")
        TrackParser.linkSession(file, session.agent, session.id, url = "", airId = airLocalIds[session.id].orEmpty())
        val track = TrackParser.parse(file)
        statusLabel.text = TabNavigator.adoptSession(project, track, session, airLocalIds[session.id]) {
            statusLabel.text = it
            reload()
        }
        reload()
    }

    private fun linkToTrack() {
        val session = selectedOrHint()?.session ?: return
        val agent = AgentInfo.labelFor(session.agent)
        val tracks = service.loadTracks().filter { it.owner == session.agent }
        if (tracks.isEmpty()) {
            statusLabel.text = "No track belongs to $agent. Use Make Track, or Switch Agent on a track first."
            return
        }
        val titles = tracks.map { it.title }.toTypedArray()
        val chosen = Messages.showEditableChooseDialog(
            "Track of this $agent session:",
            "Link to Track",
            Messages.getQuestionIcon(),
            titles,
            titles.first(),
            null,
        ) ?: return
        val track = tracks.firstOrNull { it.title.equals(chosen.trim(), ignoreCase = true) } ?: return
        val linkedElsewhere = track.session.url.isNotBlank() || track.session.airId.isNotBlank() ||
            (SessionCatalog.SESSION_ID.matches(track.session.id) && track.session.id != session.id)
        if (linkedElsewhere && Messages.showYesNoDialog(
                project,
                "'${track.title}' is tied to another session. Tie it to this one instead?",
                "Link to Track",
                Messages.getQuestionIcon(),
            ) != Messages.YES
        ) {
            return
        }
        val openTab = TabNavigator.listOpenAgentTabs(project).firstOrNull { it.sessionId == session.id }
        TrackParser.linkSession(track.file, session.agent, session.id, openTab?.url.orEmpty(), airLocalIds[session.id].orEmpty())
        statusLabel.text = "Tied this session to the track '${track.title}'."
        reload()
    }

    private class Model : AbstractTableModel() {
        private val time = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())
        private val columns = listOf("Session", "Agent", "Track", "Last Active")

        var rows: List<Row> = emptyList()
            set(value) {
                field = value
                fireTableDataChanged()
            }

        override fun getRowCount(): Int = rows.size
        override fun getColumnCount(): Int = columns.size
        override fun getColumnName(column: Int): String = columns[column]
        override fun getValueAt(rowIndex: Int, columnIndex: Int): Any = rows[rowIndex].let { row ->
            when (columnIndex) {
                0 -> row.session.title
                1 -> AgentInfo.labelFor(row.session.agent)
                2 -> row.track?.title ?: "—"
                else -> time.format(row.session.updated)
            }
        }
    }

    private inner class Renderer : DefaultTableCellRenderer() {
        override fun getTableCellRendererComponent(
            table: JTable,
            value: Any?,
            isSelected: Boolean,
            hasFocus: Boolean,
            row: Int,
            column: Int,
        ): Component {
            val c = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
            val item = model.rows.getOrNull(table.convertRowIndexToModel(row)) ?: return c
            val modelColumn = table.convertColumnIndexToModel(column)
            icon = if (modelColumn == 1) AgentIcons.forAgent(item.session.agent, project) else null
            iconTextGap = JBUI.scale(6)
            border = JBUI.Borders.empty(0, 8)
            toolTipText = if (modelColumn == 0) item.session.title else null
            if (!isSelected) {
                foreground = if (item.session.automatic || (modelColumn == 2 && item.track == null)) JBColor.GRAY else table.foreground
            }
            return c
        }
    }
}
