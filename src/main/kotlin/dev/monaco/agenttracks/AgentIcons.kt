package dev.monaco.agenttracks

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.IconLoader
import java.util.concurrent.ConcurrentHashMap
import javax.swing.Icon

internal object AgentIcons {
    private val CLAUDE: Icon = IconLoader.getIcon("/icons/agent_claude.svg", AgentIcons::class.java)
    private val CODEX: Icon = IconLoader.getIcon("/icons/agent_codex.svg", AgentIcons::class.java)
    private val ANTIGRAVITY: Icon = IconLoader.getIcon("/icons/agent_antigravity.svg", AgentIcons::class.java)
    private val COPILOT: Icon = IconLoader.getIcon("/icons/agent_copilot.svg", AgentIcons::class.java)

    private val liveIcons = ConcurrentHashMap<String, Icon>()
    @Volatile
    private var lastProbeMs = 0L

    fun forAgent(agentId: String, project: Project? = null): Icon? {
        val key = agentId.trim().lowercase()
        if (key.isBlank() || key == "none") return null
        if (project != null && !liveIcons.containsKey(key)) {
            maybeProbeAirIcons(project)
        }
        return liveIcons[key] ?: fallbackIcon(key)
    }

    private fun fallbackIcon(key: String): Icon? = when (key) {
        "claude" -> CLAUDE
        "codex" -> CODEX
        "antigravity" -> ANTIGRAVITY
        "copilot" -> COPILOT
        else -> null
    }

    private fun maybeProbeAirIcons(project: Project) {
        if (project.isDisposed) return
        val now = System.currentTimeMillis()
        if (now - lastProbeMs < 5_000L) return
        lastProbeMs = now

        runCatching {
            val action = ActionManager.getInstance().getAction("AgentThreads.MainToolbar.NewThread") ?: return
            val picker = getFieldUpHierarchy(action, "picker") ?: return
            val event = AnActionEvent.createEvent(
                action,
                SimpleDataContext.getProjectContext(project),
                null,
                ActionPlaces.MAIN_TOOLBAR,
                ActionUiKind.NONE,
                null,
            )
            val snapshot = picker.javaClass.getMethod("resolveSnapshot", AnActionEvent::class.java)
                .invoke(picker, event) ?: return
            val pickerState = snapshot.javaClass.getMethod("getPickerState").invoke(snapshot) ?: return
            val rows = pickerState.javaClass.getField("rows").get(pickerState) as? List<*> ?: return

            for (row in rows) {
                if (row == null) continue
                val text = (runCatching { row.javaClass.getField("text").get(row) as? String }.getOrNull() ?: "").trim()
                val profile = runCatching { row.javaClass.getField("directLaunchProfile").get(row) }.getOrNull()
                    ?: runCatching { row.javaClass.getField("launchProfile").get(row) }.getOrNull()
                val rawAgentId = profile?.let { p ->
                    p.javaClass.methods.firstOrNull { it.name.startsWith("getAgentId") && it.parameterCount == 0 }
                        ?.invoke(p)?.toString()
                }.orEmpty()
                val hay = "$text $rawAgentId".lowercase()
                val canonical = when {
                    hay.contains("claude") -> "claude"
                    hay.contains("codex") -> "codex"
                    hay.contains("antigravity") -> "antigravity"
                    hay.contains("copilot") -> "copilot"
                    else -> continue
                }
                val icon = extractIcon(row) ?: profile?.let { extractIcon(it) }
                if (icon != null) {
                    liveIcons[canonical] = icon
                }
            }
        }
    }

    private fun extractIcon(obj: Any): Icon? {
        runCatching {
            val field = obj.javaClass.fields.firstOrNull { Icon::class.java.isAssignableFrom(it.type) }
            if (field != null) (field.get(obj) as? Icon)?.let { return it }
        }
        runCatching {
            var cls: Class<*>? = obj.javaClass
            while (cls != null) {
                val df = cls.declaredFields.firstOrNull { Icon::class.java.isAssignableFrom(it.type) }
                if (df != null) {
                    df.isAccessible = true
                    (df.get(obj) as? Icon)?.let { return it }
                }
                cls = cls.superclass
            }
        }
        runCatching {
            val method = obj.javaClass.methods.firstOrNull {
                it.parameterCount == 0 &&
                    Icon::class.java.isAssignableFrom(it.returnType) &&
                    it.name.contains("icon", ignoreCase = true)
            }
            if (method != null) (method.invoke(obj) as? Icon)?.let { return it }
        }
        return null
    }

    private fun getFieldUpHierarchy(obj: Any, fieldName: String): Any? {
        var cls: Class<*>? = obj.javaClass
        while (cls != null) {
            val f = runCatching { cls.getDeclaredField(fieldName) }.getOrNull()
            if (f != null) {
                f.isAccessible = true
                return f.get(obj)
            }
            cls = cls.superclass
        }
        return null
    }
}
