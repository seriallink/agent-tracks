package dev.monaco.agenttracks

import com.intellij.openapi.util.IconLoader
import javax.swing.Icon

internal object AgentIcons {
    private val CLAUDE: Icon = IconLoader.getIcon("/icons/agent_claude.svg", AgentIcons::class.java)
    private val CODEX: Icon = IconLoader.getIcon("/icons/agent_codex.svg", AgentIcons::class.java)
    private val ANTIGRAVITY: Icon = IconLoader.getIcon("/icons/agent_antigravity.svg", AgentIcons::class.java)
    private val COPILOT: Icon = IconLoader.getIcon("/icons/agent_copilot.svg", AgentIcons::class.java)

    fun forAgent(agentId: String): Icon? = when (agentId.trim().lowercase()) {
        "claude" -> CLAUDE
        "codex" -> CODEX
        "antigravity" -> ANTIGRAVITY
        "copilot" -> COPILOT
        else -> null
    }
}
