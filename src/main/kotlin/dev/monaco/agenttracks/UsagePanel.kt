package dev.monaco.agenttracks

import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.toolbarLayout.ToolbarLayoutStrategy
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants
import javax.swing.Timer

internal class UsagePanel(private val project: Project) : JPanel(BorderLayout()) {
    private val cardsContainer = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        border = JBUI.Borders.empty(6)
    }
    private val statusLabel = JBLabel("Loading usage...")
    private val loading = AtomicBoolean(false)
    private val timeFmt = DateTimeFormatter.ofPattern("HH:mm:ss")
    private val autoRefreshTimer: Timer

    init {
        border = JBUI.Borders.empty(2)

        val actionGroup = DefaultActionGroup().apply {
            add(iconAction("Refresh Usage", "Reload usage limits for all agents", AllIcons.Actions.Refresh) {
                refresh()
            })
            add(iconAction("Open All in Browser", "Open all agent usage pages in your browser", AllIcons.Ide.External_link_arrow) {
                listOf(
                    UsageService.CLAUDE_URL,
                    UsageService.CODEX_URL,
                    UsageService.ANTIGRAVITY_URL,
                    UsageService.COPILOT_URL,
                ).forEach { BrowserUtil.browse(it) }
            })
        }

        val toolbar = ActionManager.getInstance()
            .createActionToolbar(ActionPlaces.TOOLWINDOW_CONTENT, actionGroup, true)
        toolbar.layoutStrategy = ToolbarLayoutStrategy.WRAP_STRATEGY
        toolbar.targetComponent = this

        val scroll = JBScrollPane(
            cardsContainer,
            ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
            ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER,
        ).apply {
            border = JBUI.Borders.empty()
        }

        val footer = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(4, 6, 2, 6)
            add(statusLabel, BorderLayout.WEST)
        }

        add(toolbar.component, BorderLayout.NORTH)
        add(scroll, BorderLayout.CENTER)
        add(footer, BorderLayout.SOUTH)

        autoRefreshTimer = Timer(5 * 60 * 1000) { refresh() }.apply {
            isRepeats = true
            start()
        }

        refresh()
    }

    fun dispose() {
        autoRefreshTimer.stop()
    }

    fun refresh() {
        if (!loading.compareAndSet(false, true)) return
        statusLabel.text = "Refreshing usage..."
        ApplicationManager.getApplication().executeOnPooledThread {
            val reports = try {
                UsageService.fetchAll()
            } finally {
                loading.set(false)
            }
            ApplicationManager.getApplication().invokeLater {
                renderReports(reports)
                statusLabel.text = "Last updated: ${LocalTime.now().format(timeFmt)}"
            }
        }
    }

    private fun renderReports(reports: List<AgentUsageReport>) {
        cardsContainer.removeAll()
        for ((idx, report) in reports.withIndex()) {
            cardsContainer.add(buildCard(report))
            if (idx < reports.lastIndex) {
                cardsContainer.add(Box.createVerticalStrut(JBUI.scale(8)))
            }
        }
        cardsContainer.add(Box.createVerticalGlue())
        cardsContainer.revalidate()
        cardsContainer.repaint()
    }

    private fun buildCard(report: AgentUsageReport): JComponent {
        val card = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            alignmentX = Component.LEFT_ALIGNMENT
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(JBColor.border(), 1, true),
                JBUI.Borders.empty(8, 10, 8, 10),
            )
            maximumSize = Dimension(Int.MAX_VALUE, Int.MAX_VALUE)
        }

        // Header: Agent name + plan badge (left) | Open in Browser link (right)
        val header = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
            maximumSize = Dimension(Int.MAX_VALUE, JBUI.scale(24))
        }
        val titleText = if (report.plan.isNotBlank()) "${report.title} (${report.plan})" else report.title
        val titleLabel = JBLabel(titleText).apply {
            font = font.deriveFont(Font.BOLD)
            icon = AgentIcons.forAgent(report.agentId, project)
            iconTextGap = JBUI.scale(6)
        }
        header.add(titleLabel, BorderLayout.WEST)

        if (report.browserUrl.isNotBlank()) {
            val link = ActionLink("Open in Browser") {
                BrowserUtil.browse(report.browserUrl)
            }.apply {
                setExternalLinkIcon()
                toolTipText = report.browserUrl
            }
            header.add(link, BorderLayout.EAST)
        }
        card.add(header)

        if (report.bars.isNotEmpty()) {
            card.add(Box.createVerticalStrut(JBUI.scale(6)))
            for ((i, bar) in report.bars.withIndex()) {
                card.add(buildBarRow(bar))
                if (i < report.bars.lastIndex) {
                    card.add(Box.createVerticalStrut(JBUI.scale(6)))
                }
            }
        }

        if (report.note.isNotBlank()) {
            card.add(Box.createVerticalStrut(JBUI.scale(6)))
            val noteLabel = JBLabel("<html><body style='width:220px'>${escapeHtml(report.note)}</body></html>").apply {
                foreground = JBColor.GRAY
                font = font.deriveFont(font.size2D - 1f)
                alignmentX = Component.LEFT_ALIGNMENT
            }
            card.add(noteLabel)
        }

        return card
    }

    private fun buildBarRow(bar: UsageBar): JComponent {
        val row = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
            maximumSize = Dimension(Int.MAX_VALUE, JBUI.scale(48))
        }

        val top = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
            maximumSize = Dimension(Int.MAX_VALUE, JBUI.scale(18))
        }
        val lbl = JBLabel(bar.label).apply {
            font = font.deriveFont(font.size2D - 0.5f)
        }
        val pct = JBLabel(bar.detail).apply {
            font = font.deriveFont(Font.BOLD, font.size2D - 0.5f)
            foreground = colorForUsedPercent(bar.usedPercent)
        }
        top.add(lbl, BorderLayout.WEST)
        top.add(pct, BorderLayout.EAST)
        row.add(top)

        row.add(Box.createVerticalStrut(JBUI.scale(3)))
        row.add(SlimProgressBar(bar.usedPercent, colorForUsedPercent(bar.usedPercent)))

        if (bar.resetText.isNotBlank()) {
            row.add(Box.createVerticalStrut(JBUI.scale(2)))
            val reset = JBLabel(bar.resetText).apply {
                foreground = JBColor.GRAY
                font = font.deriveFont(font.size2D - 1.5f)
                alignmentX = Component.LEFT_ALIGNMENT
            }
            row.add(reset)
        }

        return row
    }

    private fun colorForUsedPercent(usedPercent: Int): Color = when {
        usedPercent >= 85 -> JBColor(Color(0xC62828), Color(0xEF5350))
        usedPercent >= 60 -> JBColor(Color(0xC66900), Color(0xFFAB40))
        else -> JBColor(Color(0x2E7D32), Color(0x81C784))
    }

    private fun escapeHtml(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun iconAction(text: String, desc: String, icon: javax.swing.Icon, run: () -> Unit): AnAction =
        object : DumbAwareAction(text, desc, icon) {
            override fun actionPerformed(e: AnActionEvent) = run()
        }
}

private class SlimProgressBar(
    private val usedPercent: Int,
    private val fillColor: Color,
) : JComponent() {
    private val trackColor = JBColor(Color(0xE0E0E0), Color(0x3C3F41))

    init {
        alignmentX = Component.LEFT_ALIGNMENT
        preferredSize = Dimension(100, JBUI.scale(6))
        minimumSize = Dimension(40, JBUI.scale(6))
        maximumSize = Dimension(Int.MAX_VALUE, JBUI.scale(6))
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val w = width
            val h = height
            val arc = h
            g2.color = trackColor
            g2.fillRoundRect(0, 0, w, h, arc, arc)

            val clamped = usedPercent.coerceIn(0, 100)
            if (clamped > 0) {
                val fillW = ((w * clamped) / 100.0).toInt().coerceAtLeast(h)
                g2.color = fillColor
                g2.fillRoundRect(0, 0, fillW.coerceAtMost(w), h, arc, arc)
            }
        } finally {
            g2.dispose()
        }
    }
}
