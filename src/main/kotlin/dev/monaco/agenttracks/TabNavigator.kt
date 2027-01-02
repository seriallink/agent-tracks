package dev.monaco.agenttracks

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.wm.ToolWindowManager
import java.awt.datatransfer.StringSelection
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.Timer

enum class TabActivity {
    CLOSED,
    OPEN,

    /** The turn ended, but commands or subagents it started are still running. */
    BACKGROUND,
    WORKING,
    UNREAD,
    NEEDS_ACTION,
}

data class OpenAgentTab(
    val file: VirtualFile,
    val title: String,
    val agent: String,
    val url: String,
    val activity: TabActivity = TabActivity.OPEN,
    val localSessionId: String = "",

    /** The Claude Code session the tab shows; empty for the other agents and for a tab with no session yet. */
    val sessionId: String = "",
)

object TabNavigator {
    /**
     * How long to wait for the page of a Claude Code tab. The first tab of a project also starts the Node.js
     * backend of the Claude Code plugin, which can take over half a minute.
     */
    private const val CLAUDE_LOAD_MS = 180_000L

    /** How long a new tab keeps the track's title while its page settles. */
    private const val CLAUDE_SETTLE_MS = 20_000L

    private const val AIR_SEARCH_MAX_MS = 45_000L
    private const val AIR_SEARCH_STALLED_TICKS = 6
    private val LOG = Logger.getInstance(TabNavigator::class.java)

    internal data class CatalogCandidate(
        val title: String,
        val agent: String,
        val updatedAtMs: Long,
        val archived: Boolean,
        val rowId: Any,
    )

    internal fun selectBestCatalogCandidate(
        candidates: List<CatalogCandidate>,
        candidateNames: List<String>,
        targetOwner: String,
    ): CatalogCandidate? {
        val owner = targetOwner.lowercase()
        val matching = candidates
            .filter { !it.archived && it.title.isNotBlank() && matchesTrackTitle(it.title, candidateNames) }
            .filter { owner.isBlank() || owner == "none" || it.agent == owner }
        if (matching.isEmpty()) return null
        // Prefer exact title match (e.g. "Tests") over handoff-prefixed duplicates (e.g. "/track take tests").
        val exact = matching.filter { c -> candidateNames.any { it == c.title.trim().lowercase() } }
        val pool = if (exact.isNotEmpty()) exact else matching
        return pool.maxByOrNull { it.updatedAtMs }
    }

    fun copyToClipboard(text: String) {
        CopyPasteManager.getInstance().setContents(StringSelection(text))
    }

    fun openTrackFile(project: Project, track: AgentTrack): Boolean {
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(track.file) ?: return false
        FileEditorManager.getInstance(project).openFile(vf, true)
        return true
    }

    /**
     * Pure helper: normalizes any raw agent id / URL segment (including hex-encoded `acp.dynamic.<hex>`)
     * into a canonical lowercase agent id (`claude`, `codex`, `antigravity`, `copilot`, or `air`).
     */
    internal fun normalizeAgentId(raw: String): String {
        val tokens = raw.split(Regex("\\s+")).filter { it.isNotBlank() }
        val expanded = tokens.joinToString(" ") { decodeAcpSegment(it) }.lowercase()
        return when {
            expanded.contains("codex") -> "codex"
            expanded.contains("antigravity") -> "antigravity"
            expanded.contains("copilot") -> "copilot"
            expanded.contains("claude") -> "claude"
            expanded.isNotBlank() -> expanded.trim()
            else -> "air"
        }
    }

    internal fun decodeAcpSegment(segment: String): String {
        val prefix = "acp.dynamic."
        if (!segment.startsWith(prefix)) return segment
        val hex = segment.removePrefix(prefix)
        if (hex.length % 2 != 0 || !hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            return segment
        }
        return runCatching {
            val bytes = ByteArray(hex.length / 2) { i ->
                hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            String(bytes, Charsets.UTF_8)
        }.getOrDefault(segment)
    }

    internal fun detectAgentFromMeta(url: String, className: String, directAgentId: String = "", profileAgentId: String = ""): String? {
        val lowUrl = url.lowercase()
        val cls = className.lowercase()
        if (lowUrl.startsWith("claude-code://") || cls.contains("claudecodevirtualfile")) {
            return "claude"
        }
        if (lowUrl.startsWith("agent-thread-view://") || cls.contains("agentthreadviewvirtualfile")) {
            val parts = url.removePrefix("agent-thread-view://").split("/")
            val agentSeg = parts.getOrNull(1).orEmpty()
            return normalizeAgentId("$directAgentId $profileAgentId $agentSeg")
        }
        return null
    }

    /**
     * Detects which agent owns an open editor VirtualFile based on its live agentId, URL and class.
     */
    fun detectAgent(vf: VirtualFile): String? {
        val lowUrl = vf.url.lowercase()
        val cls = vf.javaClass.name.lowercase()
        if (lowUrl.startsWith("claude-code://") || cls.contains("claudecodevirtualfile")) {
            return "claude"
        }
        if (lowUrl.startsWith("agent-thread-view://") || cls.contains("agentthreadviewvirtualfile")) {
            val directAgentId = runCatching {
                vf.javaClass.methods
                    .firstOrNull { it.name.startsWith("getAgentId") && it.parameterCount == 0 }
                    ?.invoke(vf)?.toString()
            }.getOrNull().orEmpty()
            val profileAgentId = if (directAgentId.isBlank()) {
                runCatching {
                    val profile = vf.javaClass.getMethod("getLaunchProfile").invoke(vf)
                    profile?.javaClass?.methods
                        ?.firstOrNull { it.name.startsWith("getAgentId") && it.parameterCount == 0 }
                        ?.invoke(profile)?.toString()
                }.getOrNull().orEmpty()
            } else ""
            return detectAgentFromMeta(vf.url, vf.javaClass.name, directAgentId, profileAgentId)
        }
        return null
    }

    fun detectActivity(vf: VirtualFile): TabActivity {
        // Claude Code (swttch): ClaudeCodeVirtualFile.getBadgeState() -> NONE, WORKING, AWAITING, UNREAD
        val badge = runCatching {
            vf.javaClass.getMethod("getBadgeState").invoke(vf)?.toString()
        }.getOrNull()
        if (badge != null) {
            return when (badge.uppercase()) {
                "AWAITING" -> TabActivity.NEEDS_ACTION
                "UNREAD" -> TabActivity.UNREAD
                "WORKING" -> TabActivity.WORKING
                else -> {
                    val path = runCatching { vf.javaClass.getMethod("getCurrentPath").invoke(vf) as? String }.getOrNull()
                    if (BackgroundTasks.count(path.orEmpty()) > 0) TabActivity.BACKGROUND else TabActivity.OPEN
                }
            }
        }

        // JetBrains Air: AgentThreadViewVirtualFile.getThreadActivity() -> READY, DRAFT, PROCESSING, REVIEWING, NEEDS_INPUT, UNREAD
        val airActivity = runCatching {
            vf.javaClass.getMethod("getThreadActivity").invoke(vf)?.toString()
        }.getOrNull()
        if (airActivity != null) {
            return when (airActivity.uppercase()) {
                "NEEDS_INPUT" -> TabActivity.NEEDS_ACTION
                "UNREAD" -> TabActivity.UNREAD
                "PROCESSING", "REVIEWING" -> TabActivity.WORKING
                else -> TabActivity.OPEN
            }
        }

        return TabActivity.OPEN
    }

    fun extractLocalSessionId(vf: VirtualFile): String {
        return runCatching {
            val lsi = vf.javaClass.getMethod("getLocalSessionIdentity").invoke(vf) ?: return ""
            val lsid = lsi.javaClass.getMethod("getLocalSessionId").invoke(lsi) ?: return ""
            lsid.javaClass.getMethod("getValue").invoke(lsid)?.toString().orEmpty()
        }.getOrDefault("")
    }

    fun listOpenAgentTabs(project: Project): List<OpenAgentTab> {
        val fem = FileEditorManager.getInstance(project)
        return fem.openFiles.mapNotNull { vf ->
            val agent = detectAgent(vf) ?: return@mapNotNull null
            val title = vf.presentableName.trim().ifEmpty { vf.name.trim() }
            OpenAgentTab(vf, title, agent, vf.url, detectActivity(vf), extractLocalSessionId(vf), claudeSessionOf(vf))
        }
    }

    /** The command, in its former name too, that an agent may use as the title of a session. */
    internal val HANDOFF_TITLE_RE =
        Regex("^(?:/?handoff|/track)(?:\\s+(?:take|save|resume|new|start|reload))?\\s+", RegexOption.IGNORE_CASE)
    private val HANDOFF_SUFFIX_RE = Regex("^(?:take|save|resume|claim)\\s+(.+?)\\s+handoff$", RegexOption.IGNORE_CASE)

    internal fun normalizeTabTitle(title: String): String {
        val trimmed = title.trim()
        val suffixMatch = HANDOFF_SUFFIX_RE.matchEntire(trimmed)
        if (suffixMatch != null) {
            return suffixMatch.groupValues[1].trim().lowercase()
        }
        return trimmed.replace(HANDOFF_TITLE_RE, "").trim().lowercase()
    }

    internal fun matchesTrackTitle(tabTitle: String, candidateNames: List<String>): Boolean {
        val raw = tabTitle.trim().lowercase()
        val norm = normalizeTabTitle(tabTitle)
        val slug = TrackParser.slugify(norm)
        return candidateNames.any { it == raw || it == norm || it == slug }
    }

    private fun claudeSessionOf(vf: VirtualFile): String = runCatching {
        SessionCatalog.SESSION_ID.find(vf.javaClass.getMethod("getCurrentPath").invoke(vf) as String)?.value
    }.getOrNull().orEmpty()

    private fun claudePluginClass(name: String): Class<*>? = runCatching {
        PluginManagerCore.getPlugin(PluginId.getId("com.github.yhk1038.claude-code-gui"))?.pluginClassLoader
            ?.loadClass("com.github.yhk1038.claudecodegui.$name")
    }.getOrNull()

    /** The session a Claude Code tab shows, also when the tab is closed, from the plugin's own record. */
    private fun claudeSessionOfTab(project: Project, tabUrl: String): String? = runCatching {
        val service = claudePluginClass("services.EditorTabStateService") ?: return null
        val companion = service.getField("Companion").get(null)
        val instance = companion.javaClass.getMethod("getInstance", Project::class.java).invoke(companion, project)
        val path = service.getMethod("getPath", String::class.java).invoke(instance, tabUrl.removePrefix("claude-code://")) as? String
        SessionCatalog.SESSION_ID.find(path.orEmpty())?.value
    }.getOrNull()

    /**
     * For each track, the sessions it is tied to through the tab it opened or its Air session, which the track
     * file stores instead of the agent's session id. [airLocalIds] maps session ids to Air's ids.
     */
    fun linkedSessionIds(project: Project, tracks: List<AgentTrack>, airLocalIds: Map<String, String>): Map<String, Set<String>> {
        val sessionOfAirId = airLocalIds.entries.associate { it.value to it.key }
        val openTabs = listOpenAgentTabs(project)
        return tracks.associate { track ->
            track.track to listOfNotNull(
                sessionOfAirId[track.session.airId],
                track.session.url.takeIf { it.startsWith("claude-code://") }?.let { url ->
                    openTabs.firstOrNull { it.url == url }?.sessionId?.ifEmpty { null } ?: claudeSessionOfTab(project, url)
                },
            ).toSet()
        }
    }

    /** Opens a Claude Code session in a tab, or focuses the tab that shows it. */
    private fun openClaudeSession(project: Project, sessionId: String, title: String?): Boolean = runCatching {
        val action = claudePluginClass("actions.OpenClaudeCodeAction") ?: return false
        val companion = action.getField("Companion").get(null)
        companion.javaClass.getMethod("openTab", Project::class.java, String::class.java, String::class.java)
            .invoke(companion, project, "/sessions/$sessionId", title)
        true
    }.onFailure { err ->
        LOG.warn("AgentTracks: could not open the Claude Code session $sessionId", err)
    }.getOrDefault(false)

    /**
     * Opens [session] in a tab. [airLocalId] is Air's id of it, which the other agents need. Returns what
     * happened; [onResult] gets the outcome when Air first has to load older sessions.
     */
    internal fun openSession(project: Project, session: AgentSession, airLocalId: String?, onResult: (String) -> Unit): String {
        val label = AgentInfo.labelFor(session.agent)
        val open = listOpenAgentTabs(project).firstOrNull {
            if (session.agent == "claude") it.sessionId == session.id else airLocalId != null && it.localSessionId == airLocalId
        }
        if (open != null) {
            FileEditorManager.getInstance(project).openFile(open.file, true)
            return "Focused the $label session '${session.title}'."
        }
        if (session.agent == "claude") {
            return if (openClaudeSession(project, session.id, null)) {
                "Opened the $label session '${session.title}'."
            } else {
                "Could not open '${session.title}': the Claude Code plugin did not take it."
            }
        }
        if (airLocalId == null) return "Air has no record of this $label session, so it cannot be opened from here."
        if (openAirSessionByLocalId(project, airLocalId)) return "Opened the $label session '${session.title}'."
        searchOlderAirSessions(project, airLocalId, label, session.title, onResult)
        return "Loading older Agent Sessions to find '${session.title}'..."
    }

    /**
     * Opens the session a new [track] was made for and has it agree the track's goal and scope. A Claude Code
     * session gets the commands itself, unless it is busy; for the other agents the command is copied.
     */
    internal fun adoptSession(
        project: Project,
        track: AgentTrack,
        session: AgentSession,
        airLocalId: String?,
        onResult: (String) -> Unit,
    ): String {
        val command = "/track new ${track.track}"
        copyToClipboard(command)
        val opened = openSession(project, session, airLocalId, onResult)
        if (session.agent != "claude") return "$opened Paste '$command' there."

        val deadline = System.currentTimeMillis() + CLAUDE_LOAD_MS
        var named = false
        val timer = Timer(500, null)
        fun finish(message: String) {
            timer.stop()
            onResult(message)
        }
        timer.addActionListener {
            if (project.isDisposed) return@addActionListener timer.stop()
            val expired = System.currentTimeMillis() > deadline
            val tab = listOpenAgentTabs(project).firstOrNull { it.sessionId == session.id }
            if (tab != null && !named) {
                named = true
                TrackParser.linkSession(track.file, "claude", session.id, tab.url, "")
                renameClaudeTab(project, tab.file, track.title)
            }
            when {
                tab == null -> if (expired) finish("The session did not open. Paste '$command' in it; it is copied.")
                tab.activity == TabActivity.WORKING ->
                    finish("'${track.title}' is in the middle of a turn. Paste '$command' there when it ends; it is copied.")
                trySendPromptsToClaudeTab(project, tab.file, firstMessages(track.title, null, command), keepDraft = true) ->
                    finish("Sent '$command' to '${track.title}'. A draft in its message box keeps it from being sent.")
                expired -> finish("The session did not load. Paste '$command' in it; it is copied.")
            }
        }
        timer.start()
        return opened
    }

    fun findOpenTab(project: Project, track: AgentTrack, agentOverride: String? = null): OpenAgentTab? {
        val targetAgent = (agentOverride ?: track.owner).lowercase()
        val openTabs = listOpenAgentTabs(project)
        // A tab can be closed and its session opened in another one, so the session comes before the tab.
        if (targetAgent == "claude" && track.owner == "claude" && SessionCatalog.SESSION_ID.matches(track.session.id)) {
            openTabs.firstOrNull { it.sessionId == track.session.id }?.let { return it }
        }

        // 1. Exact saved Air LocalSessionId or URL match when agent matches
        if (track.session.agent.isBlank() || track.session.agent.equals(targetAgent, ignoreCase = true)) {
            if (track.session.airId.isNotBlank()) {
                openTabs.firstOrNull { it.localSessionId == track.session.airId }?.let { return it }
            }
            if (track.session.url.isNotBlank()) {
                openTabs.firstOrNull { it.url == track.session.url }?.let { return it }
            }
        }

        // 2. Match by (title or normalized handoff title, agent)
        val names = candidateNames(track)
        val byName = openTabs.filter { tab -> matchesTrackTitle(tab.title, names) }
        if (byName.isEmpty()) return null
        if (targetAgent.isBlank() || targetAgent == "none") return byName.first()
        return byName.firstOrNull { it.agent.equals(targetAgent, ignoreCase = true) }
            ?: byName.firstOrNull { it.agent == "air" && targetAgent in setOf("codex", "antigravity", "copilot") }
    }

    private fun candidateNames(track: AgentTrack): List<String> = listOfNotNull(
        track.session.title.takeIf { it.isNotBlank() },
        track.title.takeIf { it.isNotBlank() },
        track.track.takeIf { it.isNotBlank() },
    ).map { it.lowercase() }.distinct()

    fun focusOrOpenForTrack(
        project: Project,
        track: AgentTrack,
        runHandoffIfNew: Boolean = false,
        contextFile: Path? = null,
        verb: String = "take",
        model: AgentModel? = null,
        onAsyncResult: ((String) -> Unit)? = null,
    ): String {
        val fem = FileEditorManager.getInstance(project)
        val owner = track.owner.lowercase()

        // 1. Focus already-open tab matching (title, owner)
        val openTab = findOpenTab(project, track)
        if (openTab != null) {
            fem.openFile(openTab.file, true)
            if (HANDOFF_TITLE_RE.containsMatchIn(openTab.title)) {
                renameAirSessionIfSupported(project, openTab.file, track.title)
            }
            if (track.session.url != openTab.url || (openTab.localSessionId.isNotBlank() && track.session.airId != openTab.localSessionId)) {
                runCatching { TrackParser.updateSessionUrl(track.file, owner, openTab.url, openTab.localSessionId.ifBlank { null }) }
            }
            return "Focused ${AgentInfo.labelFor(openTab.agent)} tab '${openTab.title}'."
        }

        // 2. For Air agents (Codex, Antigravity, Copilot):
        //    2a. Reopen directly by plugin-saved `session.air_id` (LocalSessionId) — bypasses "Show more..." pagination!
        //    2b. Fallback: reopen from Air's loaded Agent Sessions catalog by (title, owner).
        if (owner in setOf("codex", "antigravity", "copilot")) {
            if (track.session.airId.isNotBlank() &&
                (track.session.agent.isBlank() || track.session.agent.equals(owner, ignoreCase = true))
            ) {
                if (openAirSessionByLocalId(project, track.session.airId)) {
                    return "Reopened ${AgentInfo.labelFor(owner)} session '${track.title}'."
                }
            }
            val openedFromCatalog = openClosedAirSessionFromCatalog(project, track)
            if (openedFromCatalog != null) {
                return "Reopened ${AgentInfo.labelFor(owner)} session '$openedFromCatalog'."
            }
            if (!runHandoffIfNew && track.session.airId.isNotBlank() &&
                (track.session.agent.isBlank() || track.session.agent.equals(owner, ignoreCase = true))
            ) {
                searchOlderAirSessions(project, track.session.airId, AgentInfo.labelFor(owner), track.title, onAsyncResult)
                return "Loading older Agent Sessions to find the ${AgentInfo.labelFor(owner)} session for '${track.title}'..."
            }
        }

        // 3. For Claude Code (`claude-code://`): reopen closed tab by saved URL and restore its display name.
        if (owner == "claude" && track.session.url.isNotBlank() &&
            (track.session.agent.isBlank() || track.session.agent.equals(owner, ignoreCase = true))
        ) {
            val savedVf = VirtualFileManager.getInstance().findFileByUrl(track.session.url)
            if (savedVf != null) {
                applyTrackTitleIfSupported(savedVf, track.title)
                fem.openFile(savedVf, true)
                runCatching { FileEditorManagerEx.getInstanceEx(project).updateFilePresentation(savedVf) }
                return "Reopened ${AgentInfo.labelFor(owner)} tab '${track.title}'."
            }
        }

        // A track made from a session, or whose tab is gone, still has the session itself.
        if (owner == "claude" && SessionCatalog.claudeTranscript(track.session.id) != null &&
            openClaudeSession(project, track.session.id, track.title)
        ) {
            return "Reopened ${AgentInfo.labelFor(owner)} session '${track.title}'."
        }

        // 3. No existing tab for this owner -> copy resume command & open a new tab for that agent
        val resumeCmd = "/track $verb ${track.track}"
        val contextHint = contextFile?.let {
            " First read `${it.toString().replace("\\", "/")}` (recent turns exported from the previous agent) so you continue directly from the real conversation."
        }.orEmpty()
        // A new track has nothing to take over; the skill agrees its goal and scope with the user instead.
        val richHandoffPrompt = if (verb != "take") {
            resumeCmd
        } else {
            "$resumeCmd —$contextHint Reply in the conversation's language with the full structured summary inline " +
                "(Goal, Repo/Worktrees/PRs, Done and verified, Next steps, Pending decisions, Do not repeat) " +
                "and preserve existing track notes."
        }
        copyToClipboard(if (contextFile != null) richHandoffPrompt else resumeCmd)

        return when (owner) {
            "claude" -> {
                val beforeFiles = fem.openFiles.toSet()
                if (openNewClaudeTab(project)) {
                    val promptToSend = if (runHandoffIfNew) richHandoffPrompt else null
                    scheduleClaudeTabSync(project, track, beforeFiles, promptToSend, model) {
                        onAsyncResult?.invoke("'${track.title}' did not load. Paste '$resumeCmd' there once it does.")
                    }
                    if (promptToSend != null) {
                        "Opened Claude Code tab '${track.title}' and sending '$resumeCmd'."
                    } else {
                        "Opened new Claude Code tab '${track.title}'. Copied '$resumeCmd'."
                    }
                } else {
                    ToolWindowManager.getInstance(project).getToolWindow("Claude Sessions")?.activate(null, true)
                    "Activated Claude Sessions. Copied '$resumeCmd'."
                }
            }
            "codex", "antigravity", "copilot" -> {
                if (!runHandoffIfNew) {
                    ToolWindowManager.getInstance(project).getToolWindow("air.threads")?.activate(null, true)
                    if (track.session.airId.isNotBlank() || track.session.url.isNotBlank()) {
                        return "Could not reopen the ${AgentInfo.labelFor(owner)} session for '${track.title}': " +
                            "Agent Sessions does not list it (yet). Try again once it loads, open it there, " +
                            "or use Switch Agent to start a new one."
                    }
                    return "'${track.title}' (${AgentInfo.labelFor(owner)}) not linked yet — open it once in Agent Sessions to link."
                }
                val beforeFiles = fem.openFiles.toSet()
                val launched = launchAirSessionForAgent(
                    project = project,
                    owner = owner,
                    trackTitle = track.title,
                    initialPrompt = richHandoffPrompt,
                    model = model,
                )
                if (launched != null) {
                    scheduleAirTabSync(project, track, beforeFiles)
                    "Started Air session '${track.title}' ($launched) running '$resumeCmd'."
                } else {
                    val pickerOpened = openAirAgentPicker(project)
                    if (!pickerOpened) {
                        ToolWindowManager.getInstance(project).getToolWindow("air.threads")?.activate(null, true)
                    }
                    "Opened Air picker for ${AgentInfo.labelFor(owner)}. Copied '$resumeCmd'."
                }
            }
            else -> "No owner set for '${track.title}'. Copied '$resumeCmd'."
        }
    }

    fun closeOtherAgentTabsForTrack(project: Project, track: AgentTrack): Int {
        val fem = FileEditorManager.getInstance(project)
        val names = candidateNames(track)
        val owner = track.owner.lowercase()
        var closed = 0
        for (tab in listOpenAgentTabs(project)) {
            val raw = tab.title.trim().lowercase()
            val norm = normalizeTabTitle(tab.title)
            val slug = TrackParser.slugify(norm)
            if (names.any { it == raw || it == norm || it == slug } && !tab.agent.equals(owner, ignoreCase = true)) {
                fem.closeFile(tab.file)
                closed++
            }
        }
        return closed
    }

    private val DEFAULT_UNTITLED_SLUGS = setOf(
        "agents",
        "claude-code",
        "new-session",
        "new-chat",
        "untitled",
    )

    fun isDefaultUntitledSlug(slug: String): Boolean = slug in DEFAULT_UNTITLED_SLUGS

    /**
     * Imports a single open agent editor tab into `.agents/tracks/<slug>.md`, persisting its URL and `air_id`.
     * Returns the created file path, or `null` if a track with that slug already exists.
     */
    fun importSingleTab(tracksDir: Path, vf: VirtualFile, agent: String, title: String): Path? {
        Files.createDirectories(tracksDir)
        val cleanTitle = title.trim()
        val slug = TrackParser.slugify(cleanTitle)
        if (slug.isBlank()) return null
        val file = tracksDir.resolve("$slug.md")
        if (Files.exists(file)) return null
        val created = TrackParser.createTrack(
            tracksDir = tracksDir,
            title = cleanTitle,
            owner = agent,
            goal = "Imported from open tab: ${AgentInfo.labelFor(agent)}.",
            sessionUrl = vf.url,
        )
        val localId = extractLocalSessionId(vf)
        if (localId.isNotBlank()) {
            runCatching { TrackParser.updateSessionUrl(created, agent, vf.url, localId) }
        }
        return created
    }

    /**
     * Scans currently open Claude Code & Air editor tabs and creates missing `.agents/tracks/<slug>.md`
     * files, grouping duplicate tab names (e.g. multiple "Fixes" tabs) into a single track.
     */
    fun importOpenTabs(project: Project, tracksDir: Path): Int {
        Files.createDirectories(tracksDir)
        val grouped = linkedMapOf<String, MutableList<OpenAgentTab>>()
        for (tab in listOpenAgentTabs(project)) {
            val cleanTitle = tab.title.trim().replace(HANDOFF_TITLE_RE, "").trim().ifEmpty { tab.title.trim() }
            val slug = TrackParser.slugify(cleanTitle)
            if (slug.isBlank() || slug in DEFAULT_UNTITLED_SLUGS) continue
            grouped.computeIfAbsent(slug) { mutableListOf() }.add(tab.copy(title = cleanTitle))
        }
        var created = 0
        for ((slug, tabs) in grouped) {
            val file = tracksDir.resolve("$slug.md")
            if (Files.exists(file)) continue
            val primary = tabs.last()
            val agentsList = tabs.map { AgentInfo.labelFor(it.agent) }.distinct().joinToString(", ")
            TrackParser.createTrack(
                tracksDir = tracksDir,
                title = primary.title,
                owner = primary.agent,
                goal = "Imported from open tab(s): $agentsList.",
                sessionUrl = primary.url,
            )
            created++
        }
        return created
    }

    private fun listAirCatalogCandidates(
        project: Project,
        sameWorkspaceOnly: Boolean = true,
    ): Pair<Any, List<CatalogCandidate>>? {
        val tw = ToolWindowManager.getInstance(project).getToolWindow("air.threads") ?: return null
        val panel = tw.contentManager.contents.firstOrNull()?.component ?: return null

        val summaries = mutableListOf<Any>()

        // 1. Primary: full unfiltered SessionsSnapshot via modelRpcService.sessions.value.allSessions()
        //    (includes sessions folded under "Show more..." in Agent Sessions!)
        runCatching {
            val modelRpc = getDeclaredFieldUpHierarchy(panel, "modelRpcService") ?: return@runCatching
            val sessionsFlow = getDeclaredFieldUpHierarchy(modelRpc, "sessions") ?: return@runCatching
            val snapshot = sessionsFlow.javaClass.getMethod("getValue").invoke(sessionsFlow) ?: return@runCatching
            val seq = snapshot.javaClass.getMethod("allSessions").invoke(snapshot) as? Sequence<*> ?: return@runCatching
            for (s in seq) {
                if (s != null) summaries.add(s)
            }
        }

        // 2. Fallback: visible tree entries if SessionsSnapshot was unavailable
        if (summaries.isEmpty()) {
            runCatching {
                val treeState = getDeclaredFieldUpHierarchy(panel, "treeState") ?: return@runCatching
                val modelRef = treeState.javaClass.getMethod("getModel").invoke(treeState)
                val treeModel = modelRef?.javaClass?.getMethod("get")?.invoke(modelRef) ?: return@runCatching
                val entriesById = treeModel.javaClass.getMethod("getEntriesById").invoke(treeModel) as? Map<*, *>
                    ?: return@runCatching
                for ((_, entry) in entriesById) {
                    if (entry == null) continue
                    val node = runCatching { entry.javaClass.getMethod("getNode").invoke(entry) }.getOrNull() ?: continue
                    val summary = runCatching { node.javaClass.getMethod("getSession").invoke(node) }.getOrNull() ?: continue
                    summaries.add(summary)
                }
            }
        }

        val projBase = project.basePath?.replace("\\", "/")?.lowercase()
        val out = mutableListOf<CatalogCandidate>()
        for (summary in summaries) {
            val rowId = runCatching { summary.javaClass.getMethod("getRowId").invoke(summary) }.getOrNull()
                ?: continue
            val archived = runCatching {
                summary.javaClass.getMethod("getArchived").invoke(summary) as? Boolean
            }.getOrDefault(false) ?: false
            val title = (runCatching {
                summary.javaClass.getMethod("getTitle").invoke(summary) as? String
            }.getOrNull() ?: "").trim()
            val rawAgentId = runCatching {
                summary.javaClass.methods
                    .firstOrNull { (it.name.startsWith("getAgentId") || it.name.startsWith("component22")) && it.parameterCount == 0 }
                    ?.invoke(summary)?.toString()
            }.getOrNull().orEmpty()
            val updatedAt = runCatching {
                summary.javaClass.getMethod("getUpdatedAtMs").invoke(summary) as? Long
            }.getOrNull() ?: 0L

            // Filter out sessions belonging to a completely different project workspace when known
            val wsStr = runCatching {
                summary.javaClass.getMethod("getWorkspaceId").invoke(summary)?.toString()
            }.getOrNull()?.replace("\\", "/")?.lowercase()
            if (sameWorkspaceOnly && projBase != null && wsStr != null && wsStr.contains(":/") && !wsStr.contains(projBase)) {
                continue
            }

            out.add(CatalogCandidate(title, normalizeAgentId(rawAgentId), updatedAt, archived, rowId))
        }
        return panel to out
    }

    /**
     * Reopens a closed Air session by its saved `LocalSessionId`, using the row id Air itself lists for it
     * (in any workspace, including sessions folded behind "Show more..."). Returns false when Air does not
     * list the session, since Air silently ignores a request to open a row missing from its snapshot.
     */
    private fun openAirSessionByLocalId(project: Project, localSessionId: String): Boolean {
        return runCatching {
            val (panel, candidates) = listAirCatalogCandidates(project, sameWorkspaceOnly = false) ?: return false
            val match = candidates.firstOrNull { localIdOf(it.rowId) == localSessionId }
            if (match == null) {
                LOG.info(
                    "AgentTracks: Air session $localSessionId is not among the ${candidates.size} sessions " +
                        "in the Agent Sessions snapshot",
                )
                return false
            }
            openAirRow(project, panel, match.rowId)
        }.onFailure { err ->
            LOG.warn("AgentTracks: openAirSessionByLocalId failed for id=$localSessionId", err)
        }.getOrDefault(false)
    }

    /**
     * Air only lists the most recent sessions until "Show more..." is clicked, and refuses to open a row it
     * does not list. Requests one more page at a time until the track's `air_id` appears, then opens it.
     * Gives up when the list stops growing or after [AIR_SEARCH_MAX_MS].
     */
    private fun searchOlderAirSessions(
        project: Project,
        localId: String,
        label: String,
        title: String,
        onResult: ((String) -> Unit)?,
    ) {
        val startedAt = System.currentTimeMillis()
        var sizeAtLastRequest = -1
        var stalledTicks = 0

        val timer = Timer(700, null)
        fun finish(message: String) {
            timer.stop()
            onResult?.invoke(message)
        }
        timer.addActionListener {
            if (project.isDisposed) {
                timer.stop()
                return@addActionListener
            }
            val (panel, candidates) = runCatching {
                listAirCatalogCandidates(project, sameWorkspaceOnly = false)
            }.getOrNull() ?: return@addActionListener finish(
                "Could not reopen the $label session for '$title': Agent Sessions is not available.",
            )
            val match = candidates.firstOrNull { localIdOf(it.rowId) == localId }
            if (match != null) {
                val opened = runCatching { openAirRow(project, panel, match.rowId) }.getOrDefault(false)
                return@addActionListener finish(
                    if (opened) "Reopened $label session '$title'."
                    else "Found the $label session for '$title' but Air did not open it.",
                )
            }
            val timedOut = System.currentTimeMillis() - startedAt > AIR_SEARCH_MAX_MS
            if (candidates.size > sizeAtLastRequest) {
                stalledTicks = 0
                sizeAtLastRequest = candidates.size
                if (!timedOut && requestMoreAirSessions(project, panel)) return@addActionListener
            } else if (++stalledTicks < AIR_SEARCH_STALLED_TICKS && !timedOut) {
                return@addActionListener
            }
            LOG.info("AgentTracks: Air session $localId not found after loading ${candidates.size} sessions")
            ToolWindowManager.getInstance(project).getToolWindow("air.threads")?.activate(null, true)
            finish(
                "Could not reopen the $label session for '$title': Agent Sessions does not list it " +
                    "among ${candidates.size} sessions. Use Switch Agent to start a new one.",
            )
        }
        timer.initialDelay = 0
        timer.isRepeats = true
        timer.start()
    }

    /** Asks Air's Agent Sessions for one more page, as its "Show more..." row does; false when it cannot. */
    private fun requestMoreAirSessions(project: Project, panel: Any): Boolean = runCatching {
        val cl = panel.javaClass.classLoader
        val actions = cl.loadClass("com.intellij.air.frontend.session.toolwindow.ui.SessionTreePagingActionsKt")
        val wsCls = cl.loadClass("com.intellij.air.shared.core.identity.SessionWorkspaceId")
        val workspace = wsCls.getConstructor(String::class.java).newInstance(project.basePath)
        // Only the active view mode (tree or flat list) reacts; the other request is a no-op.
        val tree = actions.getMethod("showMoreTreeSessions", wsCls).invoke(null, workspace) as? Boolean ?: false
        val flat = actions.getMethod("showMoreFlattenedTreeSessions").invoke(null) as? Boolean ?: false
        tree || flat
    }.onFailure { err ->
        LOG.warn("AgentTracks: could not request more Air sessions", err)
    }.getOrDefault(false)

    private fun localIdOf(rowId: Any): String = runCatching {
        val lsi = rowId.javaClass.getMethod("getLocalSessionIdentity").invoke(rowId)
        val lsid = lsi?.javaClass?.getMethod("getLocalSessionId")?.invoke(lsi)
        lsid?.javaClass?.getMethod("getValue")?.invoke(lsid)?.toString()
    }.getOrNull().orEmpty()

    @Suppress("UNCHECKED_CAST")
    private fun openAirRow(project: Project, panel: Any, rowId: Any): Boolean {
        val controller = getDeclaredFieldUpHierarchy(panel, "interactionController") ?: return false
        val openThread = getDeclaredFieldUpHierarchy(controller, "openThread") ?: return false
        val airCl = panel.javaClass.classLoader
        val entryPointCls = airCl.loadClass("com.intellij.air.shared.threads.AgentEntryPoint")
        val openModeCls = airCl.loadClass("com.intellij.air.shared.threads.model.AgentThreadViewOpenMode")
        val entryPoint = entryPointCls.enumConstants.firstOrNull { it.toString() == "TREE_ROW" }
            ?: entryPointCls.enumConstants.first()
        val openMode = openModeCls.enumConstants.firstOrNull { it.toString() == "OPEN_AND_FOCUS" }
            ?: openModeCls.enumConstants.first()

        val fn = openThread as? Function4<Any?, Any?, Any?, Any?, Any?>
        if (fn != null) {
            fn.invoke(rowId, project, entryPoint, openMode)
        } else {
            val invokeMethod = openThread.javaClass.methods.firstOrNull {
                it.name == "invoke" && it.parameterCount == 4
            } ?: return false
            invokeMethod.isAccessible = true
            invokeMethod.invoke(openThread, rowId, project, entryPoint, openMode)
        }
        return true
    }

    /**
     * Reopens a closed Air session (Codex, Antigravity, Copilot) via Air's live `Agent Sessions`
     * catalog (`AgentThreadsToolWindowPanel.treeState` + `interactionController.openThread`),
     * matching by `(title, owner)` and picking the most recently updated non-archived session.
     */
    @Suppress("UNCHECKED_CAST")
    private fun openClosedAirSessionFromCatalog(project: Project, track: AgentTrack): String? {
        return runCatching {
            val (panel, candidates) = listAirCatalogCandidates(project) ?: return null
            val best = selectBestCatalogCandidate(candidates, candidateNames(track), track.owner) ?: return null

            if (!openAirRow(project, panel, best.rowId)) return null
            // Persist LocalSessionId from rowId so future reopens bypass "Show more..." pagination
            runCatching {
                val idVal = localIdOf(best.rowId)
                if (idVal.isNotBlank()) {
                    TrackParser.updateSessionUrl(track.file, track.owner, track.session.url, idVal)
                }
            }
            best.title
        }.onFailure { err ->
            LOG.warn("AgentTracks: openClosedAirSessionFromCatalog failed for '${track.title}' (${track.owner})", err)
        }.getOrNull()
    }

    private fun applyTrackTitleIfSupported(vf: VirtualFile, title: String) {
        if (title.isBlank()) return
        runCatching {
            vf.javaClass.getMethod("setDisplayName", String::class.java).invoke(vf, title)
        }
    }

    private fun loadAirClass(className: String, fallbackCl: ClassLoader? = null): Class<*>? {
        val candidates = linkedSetOf<ClassLoader>()
        val airPlugin = PluginManagerCore.getPlugin(PluginId.getId("com.intellij.air"))
        airPlugin?.pluginClassLoader?.let { candidates.add(it) }
        if (airPlugin != null) {
            runCatching {
                val content = airPlugin.javaClass.getMethod("getContent").invoke(airPlugin)
                val modules = content?.javaClass?.getMethod("getModules")?.invoke(content) as? Iterable<*>
                modules?.forEach { mod ->
                    val desc = runCatching { mod?.javaClass?.getMethod("getDescriptor")?.invoke(mod) }.getOrNull()
                    val cl = runCatching { desc?.javaClass?.getMethod("getPluginClassLoader")?.invoke(desc) as? ClassLoader }.getOrNull()
                    if (cl != null) candidates.add(cl)
                }
            }
            runCatching {
                val field = getDeclaredFieldUpHierarchy(airPlugin, "contentModules") as? Iterable<*>
                field?.forEach { desc ->
                    val cl = runCatching { desc?.javaClass?.getMethod("getPluginClassLoader")?.invoke(desc) as? ClassLoader }.getOrNull()
                    if (cl != null) candidates.add(cl)
                }
            }
        }
        fallbackCl?.let { candidates.add(it) }
        for (cl in candidates) {
            val loaded = runCatching { cl.loadClass(className) }.getOrNull()
            if (loaded != null) return loaded
        }
        return null
    }

    /**
     * Renames an Air session tab (`AgentThreadViewVirtualFile`) as a manual title so ACP/Codex/Copilot
     * agents do not overwrite it with `/track take ...`, and forces the editor tab presentation to refresh.
     */
    fun renameAirSessionIfSupported(project: Project, vf: VirtualFile, newTitle: String): Boolean {
        if (newTitle.isBlank()) return false
        return runCatching {
            val identity = vf.javaClass.getMethod("getLocalSessionIdentity").invoke(vf) ?: return false
            val app = ApplicationManager.getApplication()
            var renamed = false

            // 1. Primary: AgentThreadRenameService.renameSession(identity, newTitle) — works even if Agent Sessions is closed
            val renameServiceCls = loadAirClass("com.intellij.air.session.runtime.service.AgentThreadRenameService", vf.javaClass.classLoader)
            if (renameServiceCls != null) {
                val service = app.getService(renameServiceCls)
                val method = renameServiceCls.methods.firstOrNull {
                    it.name == "renameSession" && it.parameterCount == 2
                }
                if (service != null && method != null) {
                    method.invoke(service, identity, newTitle)
                    renamed = true
                }
            }

            // 2. Secondary: modelRpcService.renameSession(identity, newTitle) on the air.threads panel
            if (!renamed) {
                val tw = ToolWindowManager.getInstance(project).getToolWindow("air.threads")
                val panel = tw?.contentManagerIfCreated?.contents?.firstOrNull()?.component
                val modelRpc = panel?.let { getDeclaredFieldUpHierarchy(it, "modelRpcService") }
                val rpcMethod = modelRpc?.javaClass?.methods?.firstOrNull {
                    it.name == "renameSession" && it.parameterCount == 2
                }
                if (modelRpc != null && rpcMethod != null) {
                    rpcMethod.invoke(modelRpc, identity, newTitle)
                    renamed = true
                }
            }

            // 3. Fallback: AgentLaunchedThreadRenames.renameLaunchedSession(identity, newTitle)
            if (!renamed) {
                val renamesClass = loadAirClass("com.intellij.air.session.runtime.service.AgentLaunchedThreadRenames", vf.javaClass.classLoader)
                val service = renamesClass?.let { app.getService(it) }
                val renameMethod = renamesClass?.methods?.firstOrNull {
                    it.name == "renameLaunchedSession" && it.parameterCount == 2
                }
                if (service != null && renameMethod != null) {
                    renameMethod.invoke(service, identity, newTitle)
                    renamed = true
                }
            }

            if (renamed) {
                refreshAirTabTitle(project, vf, newTitle)
                Timer(600) {
                    if (!project.isDisposed) refreshAirTabTitle(project, vf, newTitle)
                }.apply {
                    isRepeats = false
                    start()
                }
            }
            renamed
        }.onFailure { err ->
            LOG.warn("AgentTracks: renameAirSessionIfSupported failed for '$newTitle'", err)
        }.getOrDefault(false)
    }

    private fun refreshAirTabTitle(project: Project, vf: VirtualFile, newTitle: String) {
        runCatching {
            vf.javaClass.getMethod("updateBootstrapThreadTitle", String::class.java).invoke(vf, newTitle)
        }
        runCatching {
            FileEditorManagerEx.getInstanceEx(project).updateFilePresentation(vf)
        }
    }

    /**
     * Opens a new Claude Code (`swttch`) editor tab directly via `OpenClaudeCodeAction.Companion.newTab(project, null)`,
     * bypassing `NewClaudeCodeTabAction.update()` which disables the action unless a Claude tab is already focused.
     */
    private fun openNewClaudeTab(project: Project): Boolean {
        val opened = runCatching {
            val openAction = ActionManager.getInstance().getAction("ClaudeCode.Open")
                ?: ActionManager.getInstance().getAction("ClaudeCode.NewTab")
                ?: return@runCatching false
            val cl = openAction.javaClass.classLoader
            val openCls = cl.loadClass("com.github.yhk1038.claudecodegui.actions.OpenClaudeCodeAction")
            val companion = openCls.getField("Companion").get(null) ?: return@runCatching false
            val newTab = companion.javaClass.getMethod("newTab", Project::class.java, String::class.java)
            newTab.invoke(companion, project, null)
            true
        }.onFailure { err ->
            LOG.warn("AgentTracks: OpenClaudeCodeAction.Companion.newTab failed", err)
        }.getOrDefault(false)
        if (opened) return true
        return invokeActionById(project, "ClaudeCode.NewTab") || invokeActionById(project, "ClaudeCode.Open")
    }

    fun renameClaudeTab(project: Project, vf: VirtualFile, newTitle: String) {
        if (newTitle.isBlank()) return
        // swttch replaces the display name with the session's generated title unless the tab has a custom
        // title, which is what its own rename stores.
        runCatching {
            val tabId = vf.javaClass.getMethod("getTabId").invoke(vf) as? String ?: return@runCatching
            val serviceCls = vf.javaClass.classLoader
                .loadClass("com.github.yhk1038.claudecodegui.services.EditorTabStateService")
            val companion = serviceCls.getField("Companion").get(null)
            val service = companion.javaClass.getMethod("getInstance", Project::class.java).invoke(companion, project)
            serviceCls.getMethod("setCustomTitle", String::class.java, String::class.java)
                .invoke(service, tabId, newTitle)
        }.onFailure { err ->
            LOG.warn("AgentTracks: could not store the custom title of Claude Code tab '${vf.name}'", err)
        }
        applyTrackTitleIfSupported(vf, newTitle)
        runCatching { FileEditorManagerEx.getInstanceEx(project).updateFilePresentation(vf) }
    }

    /**
     * Brings an agent tab into view and runs [command] in it. A Claude Code session gets it typed and sent,
     * unless it is busy or its message box holds a draft; for the other agents it is copied. Returns what
     * happened; [onResult] gets the outcome of a tab that still has to load.
     */
    fun runInTab(project: Project, tab: OpenAgentTab, command: String, onResult: (String) -> Unit): String {
        FileEditorManager.getInstance(project).openFile(tab.file, true)
        copyToClipboard(command)
        val pasteIt = "Paste '$command' there; it is copied."
        return when {
            tab.agent != "claude" -> "Opened '${tab.title}'. $pasteIt"
            tab.activity == TabActivity.WORKING || tab.activity == TabActivity.NEEDS_ACTION ->
                "'${tab.title}' is in the middle of a turn. $pasteIt"
            trySendPromptToClaudeTab(project, tab.file, command, keepDraft = true) ->
                "Sent '$command' to '${tab.title}'. A draft in its message box keeps it from being sent."
            else -> {
                sendWhenLoaded(project, tab.file, command) { sent ->
                    onResult(if (sent) "Sent '$command' to '${tab.title}'." else "'${tab.title}' did not load. $pasteIt")
                }
                "Waiting for '${tab.title}' to load..."
            }
        }
    }

    /** Runs [command] in the session of [track], reopening it when it is closed. */
    fun runInTrack(project: Project, track: AgentTrack, command: String, onResult: (String) -> Unit): String {
        findOpenTab(project, track)?.let { return runInTab(project, it, command, onResult) }
        val opened = focusOrOpenForTrack(project, track, onAsyncResult = onResult)
        val tab = findOpenTab(project, track)
        if (tab != null) return runInTab(project, tab, command, onResult)
        copyToClipboard(command)
        return "$opened Paste '$command' there; it is copied."
    }

    /**
     * Has the open session of [track] read its track and the rules again, without changing its owner. Returns
     * what happened, for the status bar.
     */
    fun reloadSession(project: Project, track: AgentTrack): String {
        val command = "/track reload ${track.track}"
        val tab = findOpenTab(project, track) ?: return "'${track.title}' has no open session to reload."
        if (tab.activity == TabActivity.WORKING || tab.activity == TabActivity.NEEDS_ACTION) {
            return "'${track.title}' is in the middle of a turn. Reload it when the turn ends."
        }
        if (tab.agent == "claude") {
            sendToClaudeTrack(project, track, command)
            return "Sent '$command'. A draft in its message box keeps it from being sent."
        }
        FileEditorManager.getInstance(project).openFile(tab.file, true)
        copyToClipboard(command)
        return "Copied '$command'. Paste it in the ${AgentInfo.labelFor(tab.agent)} session."
    }

    /**
     * Sends [command] to the Claude Code session of [track], reopening its tab or starting a session when needed.
     * A tab loads its page only when shown, so it may be selected for a moment; the user's tab comes back after.
     * [onDone] runs once the editor is back to how it was.
     */
    fun sendToClaudeTrack(project: Project, track: AgentTrack, command: String, onDone: () -> Unit = {}) {
        val editors = FileEditorManager.getInstance(project)
        val previous = editors.selectedFiles.firstOrNull()
        if (findOpenTab(project, track) == null) {
            val message = focusOrOpenForTrack(project, track, runHandoffIfNew = true, verb = "start")
            if (!message.startsWith("Reopened")) return onDone()
        }
        val tab = findOpenTab(project, track)?.file ?: return onDone()
        if (trySendPromptToClaudeTab(project, tab, command, keepDraft = true)) return onDone()

        editors.openFile(tab, true)
        sendWhenLoaded(project, tab, command) {
            // The page still has to type and submit the command.
            Timer(3_000) {
                if (!project.isDisposed && previous != null && previous.isValid && editors.selectedFiles.firstOrNull() == tab) {
                    editors.openFile(previous, true)
                }
                onDone()
            }.apply { isRepeats = false }.start()
        }
    }

    /** Retries until the page loads or [CLAUDE_LOAD_MS] pass, then calls [onDone] with whether the page took the command. */
    private fun sendWhenLoaded(project: Project, vf: VirtualFile, command: String, onDone: (Boolean) -> Unit) {
        val deadline = System.currentTimeMillis() + CLAUDE_LOAD_MS
        val timer = Timer(500, null)
        timer.addActionListener {
            if (project.isDisposed) {
                timer.stop()
                return@addActionListener
            }
            // A click on send could press the stop button of a session that is working.
            val sent = detectActivity(vf) != TabActivity.WORKING &&
                trySendPromptToClaudeTab(project, vf, command, keepDraft = true)
            if (sent || System.currentTimeMillis() > deadline) {
                timer.stop()
                onDone(sent)
            }
        }
        timer.start()
    }

    /**
     * Renames the session behind an open tab of [track], not only the tab. Claude Code keeps its own session
     * title, so the tab gets `/rename`, as if typed; it is skipped when the message box holds a draft.
     * A tab restored by the IDE loads its page only when shown, so it is selected and given time to load;
     * [onTimeout] runs if it never does. Returns false when no tab is open.
     */
    fun renameOpenSession(project: Project, track: AgentTrack, onTimeout: () -> Unit): Boolean {
        val tab = findOpenTab(project, track) ?: return false
        if (tab.agent != "claude") return renameAirSessionIfSupported(project, tab.file, track.title)
        renameClaudeTab(project, tab.file, track.title)
        val title = track.title.replace(Regex("\\s+"), " ")
        val command = "/rename $title"
        val idle = tab.activity != TabActivity.WORKING
        if (idle && trySendPromptToClaudeTab(project, tab.file, command, keepDraft = true)) return true

        FileEditorManager.getInstance(project).openFile(tab.file, true)
        sendWhenLoaded(project, tab.file, command) { sent -> if (!sent) onTimeout() }
        return true
    }

    /**
     * After invoking `ClaudeCode.NewTab`, captures the newly opened `ClaudeCodeVirtualFile`,
     * saves its `claude-code://` URL, keeps its display name set to `track.title` while the webview
     * initializes, and (when `initialPrompt` is set) injects and submits the prompt via JCEF once loaded.
     * [onTimeout] runs when the page never loads, so the prompt was not sent.
     */
    private fun scheduleClaudeTabSync(
        project: Project,
        track: AgentTrack,
        beforeFiles: Set<VirtualFile>,
        initialPrompt: String? = null,
        model: AgentModel? = null,
        onTimeout: () -> Unit,
    ) {
        var trackedVf: VirtualFile? = null
        var urlSaved = false
        var promptDispatched = initialPrompt.isNullOrBlank()
        var deadline = System.currentTimeMillis() + if (promptDispatched) CLAUDE_SETTLE_MS else CLAUDE_LOAD_MS
        val timer = Timer(800, null)
        timer.addActionListener {
            if (project.isDisposed || System.currentTimeMillis() > deadline) {
                timer.stop()
                if (!project.isDisposed && !promptDispatched) onTimeout()
                return@addActionListener
            }
            val openFiles = FileEditorManager.getInstance(project).openFiles
            if (trackedVf == null) {
                trackedVf = openFiles.firstOrNull { it !in beforeFiles && detectAgent(it) == "claude" }
            }
            val vf = trackedVf ?: return@addActionListener
            if (vf !in openFiles) {
                timer.stop()
                return@addActionListener
            }
            if (!urlSaved && vf.url.isNotBlank()) {
                runCatching { TrackParser.updateSessionUrl(track.file, "claude", vf.url) }
                urlSaved = true
            }
            if (!vf.presentableName.trim().equals(track.title, ignoreCase = false)) {
                renameClaudeTab(project, vf, track.title)
            }
            if (!promptDispatched && !initialPrompt.isNullOrBlank()) {
                promptDispatched = trySendPromptsToClaudeTab(project, vf, firstMessages(track.title, model?.id ?: AgentModels.claudeDefaultOverride(), initialPrompt))
                if (promptDispatched) deadline = System.currentTimeMillis() + CLAUDE_SETTLE_MS
            }
        }
        timer.initialDelay = 400
        timer.isRepeats = true
        timer.start()
    }

    /**
     * The messages that start a Claude Code session, each with the text its answer shows. Claude Code titles a
     * session after its first message, so the title is set first; /model applies to that session only.
     */
    internal fun firstMessages(title: String, model: String?, prompt: String): List<Pair<String, String>> =
        listOfNotNull(
            "/rename ${title.replace(Regex("\\s+"), " ")}" to "Session renamed to",
            model?.let { "/model $it" to "Set model to" },
            prompt to "",
        )

    /** Queues [messages] in the tab's page, each waiting for the answer of the one before. */
    private fun trySendPromptsToClaudeTab(
        project: Project,
        vf: VirtualFile,
        messages: List<Pair<String, String>>,
        keepDraft: Boolean = false,
    ): Boolean = messages.withIndex().all { (i, message) ->
        // A later message waits longer, so that it cannot overtake one whose own wait ran out.
        trySendPromptToClaudeTab(
            project,
            vf,
            message.first,
            keepDraft = keepDraft,
            afterText = if (i == 0) "" else messages[i - 1].second,
            maxWaitSeconds = 20 * i,
        )
    }

    /**
     * Sends a prompt to a loaded `swttch` (`ClaudeCodeFileEditor`) JCEF webview once the page is ready.
     * Uses a DOM guard (`window.__agentTracksSent`) so that one call never submits the prompt twice. With
     * [keepDraft], nothing is sent when the message box already has text. With [afterText], it waits up to
     * [maxWaitSeconds] for that text to appear in the conversation.
     */
    private fun trySendPromptToClaudeTab(
        project: Project,
        vf: VirtualFile,
        prompt: String,
        keepDraft: Boolean = false,
        afterText: String = "",
        maxWaitSeconds: Int = 0,
    ): Boolean {
        return runCatching {
            val editors = FileEditorManager.getInstance(project).getEditors(vf)
            val editor = editors.firstOrNull { it.javaClass.name.contains("ClaudeCodeFileEditor") } ?: return false
            val panel = runCatching {
                val m = editor.javaClass.getDeclaredMethod("getPanel")
                m.isAccessible = true
                m.invoke(editor)
            }.getOrNull() ?: return false

            val holder = getDeclaredFieldUpHierarchy(panel, "holder") ?: return false
            val isLoaded = runCatching {
                holder.javaClass.getMethod("isLoaded").invoke(holder) as? Boolean
            }.getOrDefault(false) ?: false
            if (!isLoaded) return false

            val jbBrowser = holder.javaClass.getMethod("getBrowser").invoke(holder) ?: return false
            val cefBrowser = jbBrowser.javaClass.getMethod("getCefBrowser").invoke(jbBrowser) ?: return false
            val execJs = cefBrowser.javaClass.getMethod(
                "executeJavaScript",
                String::class.java,
                String::class.java,
                Int::class.javaPrimitiveType,
            )

            val escaped = prompt
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "")
            val sendId = System.nanoTime().toString()
            val js = """
                (function() {
                  var sendId = "$sendId";
                  var promptText = "$escaped";
                  var tries = 0;
                  var afterText = "$afterText";
                  var waits = 0;
                  function start() {
                    if (afterText && document.body.textContent.indexOf(afterText) < 0 && ++waits < ${maxWaitSeconds * 4}) {
                      setTimeout(start, 250);
                      return;
                    }
                    setTimeout(attempt, 600);
                  }
                  function findComposer() {
                    var list = document.querySelectorAll('textarea:not([disabled]), [contenteditable="true"], [role="textbox"]');
                    for (var i = list.length - 1; i >= 0; i--) {
                      var r = list[i].getBoundingClientRect();
                      if (r.width > 80 && r.height > 15) return list[i];
                    }
                    return null;
                  }
                  function findSendButton(el) {
                    var direct = document.querySelector('button[type="submit"]:not([disabled]), button[aria-label*="send" i]:not([disabled]), button[title*="send" i]:not([disabled])');
                    if (direct) return direct;
                    var p = el.parentElement;
                    for (var depth = 0; depth < 6 && p; depth++, p = p.parentElement) {
                      var btns = p.querySelectorAll('button:not([disabled])');
                      if (btns.length > 0 && btns.length <= 12) {
                        return btns[btns.length - 1];
                      }
                    }
                    return null;
                  }
                  function attempt() {
                    if (window.__agentTracksSent === sendId) return;
                    var el = findComposer();
                    if (!el) {
                      if (++tries < 30) setTimeout(attempt, 350);
                      else console.log('[AgentTracks] composer input not found');
                      return;
                    }
                    window.__agentTracksSent = sendId;
                    var draft = (el.tagName === 'TEXTAREA' || el.tagName === 'INPUT') ? el.value : el.textContent;
                    if ($keepDraft && draft && draft.trim()) {
                      console.log('[AgentTracks] message box has a draft, nothing sent');
                      return;
                    }
                    console.log('[AgentTracks] injecting prompt into ' + el.tagName);
                    el.focus();
                    if (el.tagName === 'TEXTAREA' || el.tagName === 'INPUT') {
                      var proto = el.tagName === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
                      var setter = Object.getOwnPropertyDescriptor(proto, 'value');
                      if (setter && setter.set) setter.set.call(el, promptText);
                      else el.value = promptText;
                      el.dispatchEvent(new Event('input', { bubbles: true }));
                      el.dispatchEvent(new Event('change', { bubbles: true }));
                    } else {
                      var sel = window.getSelection();
                      var range = document.createRange();
                      range.selectNodeContents(el);
                      sel.removeAllRanges();
                      sel.addRange(range);
                      document.execCommand('insertText', false, promptText);
                      el.dispatchEvent(new InputEvent('input', { inputType: 'insertText', data: promptText, bubbles: true }));
                    }
                    setTimeout(function() {
                      var btn = findSendButton(el);
                      if (btn) {
                        console.log('[AgentTracks] clicking send button');
                        btn.click();
                      } else {
                        console.log('[AgentTracks] dispatching Enter keydown');
                        el.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true }));
                      }
                    }, 900);
                  }
                  start();
                })();
            """.trimIndent()

            LOG.info("AgentTracks: dispatching prompt JS into Claude Code tab '${vf.presentableName}'")
            execJs.invoke(cefBrowser, js, "", 0)
            true
        }.onFailure { err ->
            LOG.warn("AgentTracks: trySendPromptToClaudeTab failed", err)
        }.getOrDefault(false)
    }

    /**
     * Tracks the exact `VirtualFile` opened by `launchAirSessionForAgent` (by diffing `openFiles`
     * against `beforeFiles`) for up to 2 minutes:
     * - keeps `session.url` and `session.air_id` updated if the Air tab transitions from a draft to a live session
     * - restores the track title via `renameAirSessionIfSupported` whenever the agent generates an AI title
     *   (e.g. `Take over vulnerability handoff` or `/track take vulns`).
     */
    private fun scheduleAirTabSync(project: Project, track: AgentTrack, beforeFiles: Set<VirtualFile>) {
        var trackedVf: VirtualFile? = null
        var lastSavedUrl = ""
        var lastSavedAirId = ""
        var lastRenameMs = 0L
        val startedAt = System.currentTimeMillis()
        val maxDurationMs = 120_000L

        val timer = Timer(2500, null)
        timer.addActionListener {
            if (project.isDisposed || System.currentTimeMillis() - startedAt > maxDurationMs) {
                timer.stop()
                return@addActionListener
            }
            val openFiles = FileEditorManager.getInstance(project).openFiles
            if (trackedVf == null) {
                trackedVf = openFiles.firstOrNull { it !in beforeFiles && detectAgent(it) != null }
                    ?: findOpenTab(project, track)?.file
            }
            val vf = trackedVf ?: return@addActionListener
            if (vf !in openFiles) {
                timer.stop()
                return@addActionListener
            }

            val curUrl = vf.url
            val curAirId = extractLocalSessionId(vf)
            if ((curUrl.isNotBlank() && curUrl != lastSavedUrl) ||
                (curAirId.isNotBlank() && curAirId != lastSavedAirId)
            ) {
                runCatching {
                    TrackParser.updateSessionUrl(track.file, track.owner, curUrl, curAirId.ifBlank { null })
                }
                lastSavedUrl = curUrl
                lastSavedAirId = curAirId
            }

            val curTitle = vf.presentableName.trim().ifEmpty { vf.name.trim() }
            if (curAirId.isNotBlank() && curTitle.isNotBlank() && !curTitle.equals(track.title, ignoreCase = false)) {
                val now = System.currentTimeMillis()
                if (now - lastRenameMs > 8_000L) {
                    lastRenameMs = now
                    renameAirSessionIfSupported(project, vf, track.title)
                }
            }
        }
        timer.initialDelay = 1500
        timer.isRepeats = true
        timer.start()
    }

    private fun getDeclaredFieldUpHierarchy(obj: Any, fieldName: String): Any? {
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

    /**
     * Launches a new JetBrains Air session pre-selected for `owner` (`codex`, `antigravity`, `copilot`),
     * titled `trackTitle`, and immediately sends `initialPrompt` (`/track take <track>`) via
     * `AgentNewSessionLauncher.startWithMessage(...)`. Falls back to `launchNewSession` if unavailable.
     */
    private fun launchAirSessionForAgent(
        project: Project,
        owner: String,
        trackTitle: String,
        initialPrompt: String?,
        model: AgentModel? = null,
    ): String? {
        return runCatching {
            val action = ActionManager.getInstance().getAction("AgentThreads.MainToolbar.NewThread") ?: return null
            val surface = getDeclaredFieldUpHierarchy(action, "surface") ?: return null
            val picker = getDeclaredFieldUpHierarchy(action, "picker") ?: return null

            val event = AnActionEvent.createEvent(
                action,
                SimpleDataContext.getProjectContext(project),
                null,
                ActionPlaces.MAIN_TOOLBAR,
                ActionUiKind.NONE,
                null,
            )

            val resolveSnapshot = picker.javaClass.getMethod("resolveSnapshot", AnActionEvent::class.java)
            val snapshot = resolveSnapshot.invoke(picker, event) ?: return null

            val target = snapshot.javaClass.getMethod("getTarget").invoke(snapshot) ?: return null
            val pickerState = snapshot.javaClass.getMethod("getPickerState").invoke(snapshot) ?: return null
            val rows = pickerState.javaClass.getField("rows").get(pickerState) as? List<*> ?: return null

            var matchedRow: Any? = null
            var matchedLabel = ""
            for (row in rows) {
                if (row == null) continue
                val text = (runCatching { row.javaClass.getField("text").get(row) as? String }.getOrNull() ?: "").trim()
                val profile = runCatching { row.javaClass.getField("directLaunchProfile").get(row) }.getOrNull()
                    ?: runCatching { row.javaClass.getField("launchProfile").get(row) }.getOrNull()
                val agentId = profile?.let { p ->
                    p.javaClass.methods.firstOrNull { it.name.startsWith("getAgentId") && it.parameterCount == 0 }
                        ?.invoke(p)?.toString()
                }.orEmpty()
                val hay = "$text $agentId".lowercase()
                if (hay.contains(owner.lowercase())) {
                    matchedRow = row
                    matchedLabel = text.ifEmpty { AgentInfo.labelFor(owner) }
                    break
                }
            }
            if (matchedRow == null) return null

            val rowProfile = runCatching { matchedRow.javaClass.getField("directLaunchProfile").get(matchedRow) }.getOrNull()
                ?: runCatching { matchedRow.javaClass.getField("launchProfile").get(matchedRow) }.getOrNull()
                ?: return null

            val airCl = surface.javaClass.classLoader
            val baseProfile = if (model == null) rowProfile else withModel(airCl, rowProfile, model)
            val ctxClass = airCl.loadClass("com.intellij.air.ui.AgentNewSessionContext")
            val context = if (ctxClass.isInstance(target)) {
                target
            } else {
                val ctor = ctxClass.constructors.firstOrNull { it.parameterCount == 4 } ?: return null
                ctor.newInstance(project, null, project.basePath, null)
            }

            val entryPoint = surface.javaClass.getMethod("getPickerEntryPoint").invoke(surface)
            val workspaceId = runCatching { context.javaClass.getMethod("getSessionWorkspaceId").invoke(context) }.getOrNull()
            val projectDir = runCatching { context.javaClass.getMethod("getProjectDirectory").invoke(context) as? String }.getOrNull()
                ?: project.basePath
            val sessionFolderId = runCatching { context.javaClass.getMethod("getSessionFolderId").invoke(context) }.getOrNull()

            // Primary path (only when initialPrompt is provided, e.g. Switch Agent):
            // AgentNewSessionLauncher.startWithMessage(...) — sets tab title & sends /track once!
            val started = if (!initialPrompt.isNullOrBlank()) {
                runCatching {
                    val launcherKt = airCl.loadClass("com.intellij.air.frontend.launch.AgentNewSessionLauncherKt")
                    val launcher = launcherKt.getMethod("agentNewSessionLauncher").invoke(null)
                    val msgStartClass = airCl.loadClass("com.intellij.air.frontend.launch.AgentNewSessionMessageStart")
                    // (message, contextItems, renderedContextEnvelope, notifiesRefusal, displayText, threadTitle,
                    // sessionFolderId, requiresAirCli, singleFlightDiscriminator, defaults mask, marker)
                    val msgStartCtor = msgStartClass.constructors.first { it.parameterCount == 11 }
                    val useDefaults = 0b110001110
                    val msgStart = msgStartCtor.newInstance(
                        initialPrompt, null, null, false, initialPrompt, trackTitle.ifBlank { null },
                        sessionFolderId, false, null, useDefaults, null,
                    )
                    val startMethod = launcher.javaClass.methods.firstOrNull {
                        it.name == "startWithMessage" && it.parameterCount == 6
                    } ?: return@runCatching false
                    startMethod.invoke(launcher, workspaceId, projectDir, baseProfile, project, entryPoint, msgStart)
                    true
                }.onFailure { err ->
                    LOG.warn("AgentTracks: Air did not take the first message; opening an empty session instead", err)
                }.getOrDefault(false)
            } else {
                false
            }

            if (started) return matchedLabel

            // Secondary path: open draft in the right agent via access$launchNewSession
            val actionsKt = airCl.loadClass("com.intellij.air.ui.AgentNewSessionActionsKt")
            val launchMethod = actionsKt.methods.firstOrNull {
                it.name == "access\$launchNewSession" && it.parameterCount == 6
            } ?: return null
            launchMethod.invoke(null, surface, project, context, baseProfile, entryPoint, "AgentTracks")
            matchedLabel
        }.getOrNull()
    }

    /** Copies an Air launch profile with another model, keeping its other values and Air's default effort. */
    private fun withModel(airCl: ClassLoader, profile: Any, model: AgentModel): Any = runCatching {
        val prefsCls = airCl.loadClass("com.intellij.air.shared.prompt.AgentPromptGenerationPreferences")
        // (modelId, reasoningEffort, planReasoningEffort, modelDisplayName, defaults mask, marker)
        val prefs = prefsCls.constructors.first { it.parameterCount == 6 && it.parameterTypes[4] == Int::class.javaPrimitiveType }
            .newInstance(model.id, null, null, model.label, 0b0110, null)
        val copy = profile.javaClass.methods.first { it.name.startsWith("copy") && it.name.endsWith("\$default") }
        val types = copy.parameterTypes
        val prefsAt = types.indexOf(prefsCls)
        val fields = types.size - 3
        val callArgs = types.mapIndexed { i, type ->
            when {
                i == 0 -> profile
                i == prefsAt -> prefs
                i == types.size - 2 -> ((1 shl fields) - 1) xor (1 shl (prefsAt - 1))
                type == Boolean::class.javaPrimitiveType -> false
                else -> null
            }
        }
        copy.invoke(null, *callArgs.toTypedArray())
    }.onFailure { err ->
        LOG.warn("AgentTracks: could not select model '${model.id}'; using the default", err)
    }.getOrNull() ?: profile

    private fun openAirAgentPicker(project: Project): Boolean {
        val action = ActionManager.getInstance().getAction("AgentThreads.MainToolbar.NewThread") ?: return false
        val event = AnActionEvent.createEvent(
            action,
            SimpleDataContext.getProjectContext(project),
            null,
            ActionPlaces.MAIN_TOOLBAR,
            ActionUiKind.NONE,
            null,
        )
        return runCatching {
            action.javaClass.getMethod("openPicker", AnActionEvent::class.java).invoke(action, event)
            true
        }.getOrElse {
            invokeActionById(project, "AgentThreads.MainToolbar.NewThread")
        }
    }

    private fun invokeActionById(project: Project, actionId: String): Boolean {
        val am = ActionManager.getInstance()
        val action = am.getAction(actionId) ?: return false
        val dataContext = SimpleDataContext.getProjectContext(project)
        val event = AnActionEvent.createEvent(
            action,
            dataContext,
            null,
            ActionPlaces.MAIN_TOOLBAR,
            ActionUiKind.NONE,
            null,
        )
        action.update(event)
        if (!event.presentation.isEnabled) return false
        action.actionPerformed(event)
        return true
    }

    fun collectDiagnostics(project: Project): String = buildString {
        appendLine("=== Detected Agent Tabs ===")
        val detected = listOpenAgentTabs(project)
        if (detected.isEmpty()) {
            appendLine("  (none)")
        } else {
            for (t in detected) {
                appendLine("  [${t.agent}] activity=${t.activity} title='${t.title}' localId='${t.localSessionId}' url=${t.url}")
            }
        }

        appendLine()
        appendLine("=== Air Catalog Sessions (Agent Sessions) ===")
        val catalog = runCatching { listAirCatalogCandidates(project)?.second }.getOrNull()
        if (catalog.isNullOrEmpty()) {
            appendLine("  (none or air.threads not initialized)")
        } else {
            for (c in catalog.sortedByDescending { it.updatedAtMs }.take(25)) {
                appendLine("  [${c.agent}] archived=${c.archived} title='${c.title}' updatedAt=${c.updatedAtMs}")
            }
        }

        appendLine()
        appendLine("=== Open Editor Tabs (FileEditorManager) ===")
        val fem = FileEditorManager.getInstance(project)
        if (fem.openFiles.isEmpty()) {
            appendLine("  (none)")
        } else {
            for (vf in fem.openFiles) {
                appendLine("  presentable='${vf.presentableName}' name='${vf.name}' class=${vf.javaClass.name} fileType=${vf.fileType.name} url=${vf.url}")
            }
        }

        appendLine()
        appendLine("=== ToolWindows ===")
        val twm = ToolWindowManager.getInstance(project)
        for (id in twm.toolWindowIds.sorted()) {
            val tw = twm.getToolWindow(id) ?: continue
            val interesting = listOf("ccg", "claude", "air", "ai", "agent", "copilot", "codex")
                .any { id.lowercase().contains(it) }
            if (interesting) {
                val cm = tw.contentManagerIfCreated
                appendLine("  [$id] visible=${tw.isVisible} contents=${cm?.contentCount ?: "(not initialized)"}")
                if (cm != null) {
                    for (c in cm.contents) {
                        appendLine("    - displayName='${c.displayName}' tabName='${c.tabName}' component=${c.component.javaClass.name}")
                    }
                }
            }
        }
    }
}
