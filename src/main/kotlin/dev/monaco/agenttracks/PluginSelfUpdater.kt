package dev.monaco.agenttracks

import com.intellij.ide.plugins.InstalledPluginsTableModel
import com.intellij.ide.plugins.PluginEnabler
import com.intellij.ide.plugins.PluginInstaller
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ex.ApplicationManagerEx
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.updateSettings.impl.UpdateSettings
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import javax.swing.JComponent

object PluginSelfUpdater {
    private const val PLUGIN_ID = "dev.monaco.agent-tracks"

    data class UpdateCandidate(val version: String, val zipPath: Path)

    fun currentVersion(): String =
        PluginManagerCore.getPlugin(PluginId.getId(PLUGIN_ID))?.version ?: "0.0.0"

    private fun resolveUpdateXmlPath(): Path? {
        val fromEnv = System.getenv("AGENT_TRACKS_UPDATE_XML")?.trim()
        if (!fromEnv.isNullOrEmpty()) {
            val p = Paths.get(fromEnv)
            if (Files.isRegularFile(p)) return p
        }
        for (host in UpdateSettings.getInstance().storedPluginHosts) {
            if (!host.startsWith("file:", ignoreCase = true) || !host.contains("agent-tracks", ignoreCase = true)) {
                continue
            }
            val p = runCatching { Paths.get(URI(host)) }.getOrNull() ?: continue
            if (Files.isRegularFile(p)) return p
        }
        return null
    }

    fun parseUpdateXml(xml: String): Pair<String, String>? {
        val pluginTag = Regex("""<plugin\b[^>]*>""").find(xml)?.value ?: return null
        val version = Regex("""\bversion="([^"]+)"""").find(pluginTag)?.groupValues?.get(1) ?: return null
        val url = Regex("""\burl="([^"]+)"""").find(pluginTag)?.groupValues?.get(1) ?: return null
        return version to url
    }

    fun findLatestCandidate(xmlPath: Path? = resolveUpdateXmlPath()): UpdateCandidate? {
        if (xmlPath == null || !Files.isRegularFile(xmlPath)) return null
        val xml = runCatching { Files.readString(xmlPath) }.getOrNull() ?: return null
        val (version, url) = parseUpdateXml(xml) ?: return null
        val zipPath = runCatching { Paths.get(URI(url)) }.getOrNull() ?: return null
        if (!Files.isRegularFile(zipPath)) return null
        return UpdateCandidate(version, zipPath)
    }

    fun checkAndInstall(project: Project, parent: JComponent, onStatus: (String) -> Unit) {
        val current = currentVersion()
        val latest = findLatestCandidate()
        if (latest == null) {
            onStatus("No local updatePlugins.xml configured in Manage Plugin Repositories.")
            return
        }
        if (latest.version == current) {
            onStatus("Agent Tracks v$current is already up to date.")
            return
        }

        onStatus("Installing Agent Tracks v${latest.version} (current v$current)...")
        runCatching {
            val model = InstalledPluginsTableModel(project)
            PluginInstaller.installFromDisk(
                model,
                PluginEnabler.HEADLESS,
                latest.zipPath,
                project,
                parent,
                { data ->
                    ApplicationManager.getApplication().invokeLater {
                        if (data.restartNeeded) {
                            onStatus("Installed v${latest.version} — restart required.")
                            val restart = Messages.showYesNoDialog(
                                project,
                                "Agent Tracks v${latest.version} installed. Restart GoLand now to apply?",
                                "Agent Tracks Updated",
                                "Restart Now",
                                "Later",
                                Messages.getInformationIcon(),
                            )
                            if (restart == Messages.YES) {
                                ApplicationManagerEx.getApplicationEx().restart(true)
                            }
                        } else {
                            onStatus("Updated Agent Tracks to v${latest.version} (no restart needed).")
                        }
                    }
                },
                { _, _ -> },
            )
        }.onFailure { err ->
            onStatus("Update failed: ${err.message ?: err.javaClass.simpleName}")
        }
    }
}
