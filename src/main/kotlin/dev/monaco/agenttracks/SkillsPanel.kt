package dev.monaco.agenttracks

import com.intellij.icons.AllIcons
import com.intellij.ide.actions.RevealFileAction
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.Timer
import javax.swing.event.DocumentEvent
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

/** Lists the skills the agents can load here, shows what each one is and runs one in a session. */
internal class SkillsPanel(private val project: Project) : JPanel(BorderLayout()) {
    private val service = TrackService.getInstance(project)
    private val model = Model()
    private val table = JBTable(model)
    private val details = JBTextArea().apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        border = JBUI.Borders.empty(6, 8)
    }
    private val statusLabel = JBLabel("Loading skills...")
    private val searchField = SearchTextField(false)
    private val loading = AtomicBoolean(false)
    private val refreshTimer: Timer
    private var showPersonal = false
    private var all: List<AgentSkill> = emptyList()

    init {
        border = JBUI.Borders.empty(2)
        val actions = DefaultActionGroup().apply {
            add(action("Run", "Run the selected skill in a session", AllIcons.Actions.Execute) { run(withArguments = false) })
            add(action("Run with Arguments", "Run the selected skill with text after its name", AllIcons.Actions.RunAll) { run(withArguments = true) })
            addSeparator()
            add(action("Open SKILL.md", "Open the selected skill in the editor", AllIcons.FileTypes.Text) { openFile() })
            add(action("Open Folder", "Show the folder of the selected skill, with its scripts and references", AllIcons.Nodes.Folder) {
                selectedOrHint()?.let { RevealFileAction.openDirectory(it.file.parent.toFile()) }
            })
            add(action("Copy Command", "Copy the command that runs the selected skill", AllIcons.Actions.Copy) {
                selectedOrHint()?.let {
                    TabNavigator.copyToClipboard("/${it.name}")
                    statusLabel.text = "Copied '/${it.name}'."
                }
            })
            addSeparator()
            add(object : ToggleAction("Show Personal Skills", "Include the skills of your user folder", AllIcons.Actions.Show), DumbAware {
                override fun isSelected(e: AnActionEvent): Boolean = showPersonal
                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    showPersonal = state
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
        listOf(150, 330, 80).forEachIndexed { i, width -> table.columnModel.getColumn(i).preferredWidth = width }
        table.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showDetails() }
        table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && e.button == MouseEvent.BUTTON1) openFile()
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

        searchField.textEditor.emptyText.text = "Filter (name, description)..."
        searchField.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = applyFilter()
        })
        statusLabel.border = JBUI.Borders.empty(4, 4, 2, 4)
        add(JPanel(BorderLayout()).apply {
            add(toolbar.component, BorderLayout.NORTH)
            add(searchField, BorderLayout.SOUTH)
        }, BorderLayout.NORTH)
        add(JBSplitter(true, 0.6f).apply {
            firstComponent = JBScrollPane(table)
            secondComponent = JBScrollPane(details)
        }, BorderLayout.CENTER)
        add(statusLabel, BorderLayout.SOUTH)

        refreshTimer = Timer(20_000) { if (isShowing) reload() }.apply { start() }
        reload()
    }

    fun dispose() = refreshTimer.stop()

    private fun action(text: String, description: String, icon: Icon, run: () -> Unit): AnAction =
        object : DumbAwareAction(text, description, icon) {
            override fun actionPerformed(e: AnActionEvent) = run()
        }

    private fun reload() {
        val projectDir = project.basePath?.let(Paths::get)
        val workspace = service.resolveTracksDir()?.parent?.parent
        if (!loading.compareAndSet(false, true)) return
        ApplicationManager.getApplication().executeOnPooledThread {
            val skills = runCatching { SkillCatalog.list(projectDir, workspace, Paths.get(System.getProperty("user.home"))) }
            ApplicationManager.getApplication().invokeLater {
                loading.set(false)
                if (project.isDisposed) return@invokeLater
                all = skills.getOrElse {
                    statusLabel.text = "Could not read the skills: ${it.message}"
                    return@invokeLater
                }
                applyFilter()
            }
        }
    }

    private fun applyFilter() {
        val query = searchField.text.trim().lowercase()
        val selected = selected()?.file
        val visible = all.filter { showPersonal || it.scope != SkillScope.PERSONAL }
        val rows = visible.filter { query.isEmpty() || "${it.name} ${it.description} ${it.scope.label}".lowercase().contains(query) }
        // New rows clear the selection, and with it the details, so keep them when nothing changed.
        if (rows != model.rows) {
            model.rows = rows
            val index = rows.indexOfFirst { it.file == selected }
            if (index >= 0) table.convertRowIndexToView(index).let { table.setRowSelectionInterval(it, it) }
        }
        val hidden = all.size - visible.size
        statusLabel.text = "${rows.size} skill(s)" + if (hidden > 0) ", $hidden personal hidden" else ""
    }

    private fun selected(): AgentSkill? {
        val viewRow = table.selectedRow
        return if (viewRow < 0) null else model.rows.getOrNull(table.convertRowIndexToModel(viewRow))
    }

    private fun selectedOrHint(): AgentSkill? = selected() ?: null.also { statusLabel.text = "Select a skill first." }

    private fun showDetails() {
        val skill = selected()
        if (skill == null) {
            details.text = ""
            return
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            val outline = runCatching { SkillCatalog.outline(Files.readString(skill.file)) }.getOrDefault(emptyList())
            ApplicationManager.getApplication().invokeLater {
                if (selected() != skill) return@invokeLater
                details.text = buildString {
                    appendLine("/${skill.name}" + if (skill.argumentHint.isEmpty()) "" else " ${skill.argumentHint}")
                    appendLine("${skill.scope.label}: ${skill.file.parent.toString().replace('\\', '/')}")
                    appendLine()
                    appendLine(skill.description.ifEmpty { "No description." })
                    if (outline.isNotEmpty()) {
                        appendLine()
                        appendLine("Sections")
                        outline.forEach { appendLine("  $it") }
                    }
                }
                details.caretPosition = 0
            }
        }
    }

    private fun openFile() {
        val skill = selectedOrHint() ?: return
        val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(skill.file)
        if (file == null) statusLabel.text = "Could not open ${skill.file}." else FileEditorManager.getInstance(project).openFile(file, true)
    }

    /** Where a skill can run: a track, or an agent tab that belongs to none. */
    private class Target(val label: String, val track: AgentTrack?, val tab: OpenAgentTab?) {
        override fun toString(): String = label
    }

    private fun run(withArguments: Boolean) {
        val skill = selectedOrHint() ?: return
        val tracks = service.loadTracks().filter { it.owner != "none" }
        val tabOfTrack = tracks.associateWith { TabNavigator.findOpenTab(project, it) }
        val tracked = tabOfTrack.values.mapNotNull { it?.file }.toSet()
        val targets = TabNavigator.listOpenAgentTabs(project).filter { it.file !in tracked }
            .map { Target("Tab: ${it.title} (${AgentInfo.labelFor(it.agent)})", null, it) } +
            tracks.map { Target("${it.title} (${AgentInfo.labelFor(it.owner)})", it, tabOfTrack[it]) }
        if (targets.isEmpty()) {
            statusLabel.text = "No track or agent tab to run '/${skill.name}' in."
            return
        }
        val focused = FileEditorManager.getInstance(project).selectedFiles.firstOrNull()
        val dialog = RunSkillDialog(project, skill, targets, targets.firstOrNull { it.tab?.file == focused }, withArguments)
        if (!dialog.showAndGet()) return
        val target = dialog.target
        val command = listOf("/${skill.name}", dialog.arguments).filter { it.isNotEmpty() }.joinToString(" ")
        val onResult: (String) -> Unit = { statusLabel.text = it }
        statusLabel.text = when {
            target.tab != null -> TabNavigator.runInTab(project, target.tab, command, onResult)
            else -> TabNavigator.runInTrack(project, target.track!!, command, onResult)
        }
    }

    private class RunSkillDialog(
        project: Project,
        private val skill: AgentSkill,
        targets: List<Target>,
        focused: Target?,
        private val withArguments: Boolean,
    ) : DialogWrapper(project) {
        private val targetBox = ComboBox(targets.toTypedArray())
        private val argumentsField = JBTextField()

        val target: Target get() = targetBox.selectedItem as Target
        val arguments: String get() = if (withArguments) argumentsField.text.trim() else ""

        init {
            title = "Run /${skill.name}"
            if (focused != null) targetBox.selectedItem = focused
            argumentsField.emptyText.text = skill.argumentHint
            setOKButtonText("Run")
            init()
        }

        override fun createCenterPanel(): JComponent = FormBuilder.createFormBuilder()
            .addLabeledComponent("Run in:", targetBox)
            .apply { if (withArguments) addLabeledComponent("Arguments:", argumentsField) }
            .panel.apply { preferredSize = Dimension(420, if (withArguments) 80 else 45) }

        override fun getPreferredFocusedComponent(): JComponent = if (withArguments) argumentsField else targetBox
    }

    private class Model : AbstractTableModel() {
        private val columns = listOf("Skill", "Description", "Scope")

        var rows: List<AgentSkill> = emptyList()
            set(value) {
                field = value
                fireTableDataChanged()
            }

        override fun getRowCount(): Int = rows.size
        override fun getColumnCount(): Int = columns.size
        override fun getColumnName(column: Int): String = columns[column]
        override fun getValueAt(rowIndex: Int, columnIndex: Int): Any = rows[rowIndex].let { skill ->
            when (columnIndex) {
                0 -> skill.name
                1 -> skill.description
                else -> skill.scope.label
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
            val modelColumn = table.convertColumnIndexToModel(column)
            border = JBUI.Borders.empty(0, 8)
            if (!isSelected) foreground = if (modelColumn == 2) JBColor.GRAY else table.foreground
            return c
        }
    }
}
