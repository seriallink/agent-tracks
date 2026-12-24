package dev.monaco.agenttracks

import com.intellij.ide.plugins.IdeaPluginDescriptor
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.util.IconUtil
import java.util.concurrent.ConcurrentHashMap
import javax.swing.Icon

internal object AgentIcons {
    private const val AIR_PLUGIN_ID = "com.intellij.air"
    private const val ROW_ICON_PROVIDER = "com.intellij.air.frontend.session.toolwindow.ui.AgentThreadRowIconProvider"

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

        // 1. Probe Air's own AgentThreadRowIconProvider (exact monochrome icons used in Agent Sessions
        //    for Claude, Codex, and Copilot). Antigravity uses our dedicated monochrome SVG because
        //    Air's VirtualFile fileType is AUTO_DETECTED (plain-text lines icon).
        probeFromRowIconProvider(project)
    }

    private fun probeFromRowIconProvider(project: Project) {
        runCatching {
            val airCl = airClassLoaders(project).firstOrNull { cl ->
                runCatching { cl.loadClass(ROW_ICON_PROVIDER) }.isSuccess
            } ?: return

            val providerCls = airCl.loadClass(ROW_ICON_PROVIDER)
            val provider = providerCls.getConstructor().newInstance()
            val activityCls = airCl.loadClass("com.intellij.air.shared.core.AgentSessionActivity")
            val readyActivity = activityCls.enumConstants.firstOrNull { it.toString() == "READY" }
                ?: activityCls.enumConstants.first()
            val iconMethod = providerCls.methods.firstOrNull {
                it.name.startsWith("icon-") &&
                    it.parameterCount == 2 &&
                    it.parameterTypes[0] == String::class.java &&
                    it.parameterTypes[1] == activityCls
            } ?: return

            // Discover real raw agentIds from Air's NewThread picker & known defaults.
            // Skip "antigravity" here because a standalone AgentThreadRowIconProvider returns the generic
            // ACP icon for dynamic agents; Antigravity is resolved from open tabs (IconUtil) or our SVG fallback.
            val rawIdsByCanonical = linkedMapOf(
                "claude" to mutableListOf("claude", "claude-code"),
                "codex" to mutableListOf("codex"),
                "copilot" to mutableListOf("acp.registry.github-copilot", "copilot"),
            )

            // Prepend live agentIds discovered from Air's picker so dynamic ACP ids always match
            collectPickerRawAgentIds(project).forEach { (canonical, rawId) ->
                rawIdsByCanonical[canonical]?.add(0, rawId)
            }

            // Unknown and registry ACP agents get Air's generic icon rather than null; keep our SVG for those.
            val genericIcon = runCatching {
                iconMethod.invoke(provider, "acp.registry.agent-tracks-unknown", readyActivity) as? Icon
            }.getOrNull()
            fun isGeneric(icon: Icon): Boolean =
                genericIcon != null && (icon == genericIcon || icon.toString() == genericIcon.toString())

            for ((canonical, rawIds) in rawIdsByCanonical) {
                if (liveIcons.containsKey(canonical)) continue
                for (rawId in rawIds.distinct()) {
                    val icon = runCatching { iconMethod.invoke(provider, rawId, readyActivity) as? Icon }.getOrNull()
                    if (icon != null && !isGeneric(icon)) {
                        liveIcons[canonical] = icon
                        break
                    }
                }
            }
        }
    }

    // The Agent Sessions panel only exists after its tool window was opened, so also ask the plugin set
    // for Air's content module class loaders; reflection keeps this working across platform versions.
    private fun airClassLoaders(project: Project): List<ClassLoader> {
        val result = LinkedHashSet<ClassLoader>()
        runCatching {
            ToolWindowManager.getInstance(project).getToolWindow("air.threads")
                ?.contentManagerIfCreated?.contents?.firstOrNull()?.component
                ?.javaClass?.classLoader
        }.getOrNull()?.let(result::add)
        runCatching {
            val pluginSet = PluginManagerCore::class.java.getMethod("getPluginSetOrNull").invoke(null)
                ?: return@runCatching
            val modules = pluginSet.javaClass.getMethod("getEnabledModules").invoke(pluginSet) as? List<*>
                ?: return@runCatching
            modules.filterIsInstance<IdeaPluginDescriptor>()
                .filter { it.pluginId.idString == AIR_PLUGIN_ID }
                .mapNotNullTo(result) { it.pluginClassLoader }
        }
        return result.toList()
    }

    private fun collectPickerRawAgentIds(project: Project): List<Pair<String, String>> {
        val result = mutableListOf<Pair<String, String>>()
        runCatching {
            val action = ActionManager.getInstance().getAction("AgentThreads.MainToolbar.NewThread") ?: return result
            val picker = getFieldUpHierarchy(action, "picker") ?: return result
            val event = AnActionEvent.createEvent(
                action,
                SimpleDataContext.getProjectContext(project),
                null,
                ActionPlaces.MAIN_TOOLBAR,
                ActionUiKind.NONE,
                null,
            )
            val snapshot = picker.javaClass.getMethod("resolveSnapshot", AnActionEvent::class.java)
                .invoke(picker, event) ?: return result
            val pickerState = snapshot.javaClass.getMethod("getPickerState").invoke(snapshot) ?: return result
            val rows = pickerState.javaClass.getField("rows").get(pickerState) as? List<*> ?: return result

            for (row in rows) {
                if (row == null) continue
                val text = (runCatching { row.javaClass.getField("text").get(row) as? String }.getOrNull() ?: "").trim()
                val profile = runCatching { row.javaClass.getField("directLaunchProfile").get(row) }.getOrNull()
                    ?: runCatching { row.javaClass.getField("launchProfile").get(row) }.getOrNull()
                val rawAgentId = profile?.let { p ->
                    p.javaClass.methods.firstOrNull { it.name.startsWith("getAgentId") && it.parameterCount == 0 }
                        ?.invoke(p)?.toString()
                }.orEmpty()
                if (rawAgentId.isBlank()) continue
                val hay = "$text $rawAgentId".lowercase()
                val canonical = when {
                    hay.contains("claude") -> "claude"
                    hay.contains("codex") -> "codex"
                    hay.contains("antigravity") -> "antigravity"
                    hay.contains("copilot") -> "copilot"
                    else -> continue
                }
                result.add(canonical to rawAgentId)
            }
        }
        return result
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
