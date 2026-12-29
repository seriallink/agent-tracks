package dev.monaco.agenttracks

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.vfs.LocalFileSystem
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class AgentInfo(
    val id: String,
    val label: String,
) {
    companion object {
        val KNOWN = listOf(
            AgentInfo("claude", "Claude"),
            AgentInfo("codex", "Codex"),
            AgentInfo("antigravity", "Antigravity"),
            AgentInfo("copilot", "Copilot"),
            AgentInfo("none", "None"),
        )

        fun labelFor(id: String): String =
            KNOWN.firstOrNull { it.id.equals(id, ignoreCase = true) }?.label
                ?: id.replaceFirstChar { it.uppercase() }
    }
}

data class TrackWorktree(
    val path: String,
    val branch: String,
    val pr: String,
)

data class TrackSession(
    val agent: String = "",
    val title: String = "",
    val id: String = "",
    val url: String = "",
    val airId: String = "",
)

data class AgentTrack(
    val track: String,
    val title: String,
    val owner: String,
    val status: String,
    val updatedAt: String,
    val session: TrackSession,
    val worktrees: List<TrackWorktree>,
    val goal: String,
    val file: Path,
    val archived: Boolean = false,
    val now: String = "",
    /** What the user has to decide or do before the track can go on; empty when nothing. */
    val waiting: String = "",
    /** Who or what else holds the whole track up, on which issue, and since when; empty when nothing does. */
    val blocked: String = "",
    val blockedOn: String = "",
    val blockedSince: String = "",
    val claims: List<String> = emptyList(),
) {
    /** Why the track does not go on: what the user has to do first, then what others hold up. */
    fun reason(needsApproval: Boolean, now: OffsetDateTime = OffsetDateTime.now()): String {
        val days = runCatching { Duration.between(OffsetDateTime.parse(blockedSince), now).toDays() }.getOrDefault(0)
        val blocker = if (blocked.isEmpty()) {
            ""
        } else {
            blocked + (if (blockedOn.isEmpty()) "" else " ($blockedOn)") + (if (days > 0) " · ${days}d" else "")
        }
        return listOf(if (needsApproval) "Approval in its tab" else "", waiting, blocker).filter { it.isNotEmpty() }.joinToString("; ")
    }
}

object TrackParser {
    // Track files are written with java.nio, which the VFS only notices on its next refresh; the Tracks panel
    // reloads on VFS events, so refresh right away or it keeps acting on the previous content.
    private fun refreshInIde(file: Path) {
        if (ApplicationManager.getApplication() == null) return
        runCatching { LocalFileSystem.getInstance().refreshNioFiles(listOf(file)) }
    }

    private val FRONTMATTER_RE = Regex("^---\\n([\\s\\S]*?)\\n---\\n?([\\s\\S]*)$")
    private val KV_RE = Regex("^([\\w-]+):\\s*(.*)$")
    private val LIST_ITEM_RE = Regex("^-\\s*([\\w-]+):\\s*(.*)$")
    private val GOAL_RE = Regex("^##\\s+Goal\\s*\\n+([^\\n#][^\\n]*)", RegexOption.MULTILINE)
    private val ISO_FORMAT = DateTimeFormatter.ISO_OFFSET_DATE_TIME

    fun nowIso(): String = OffsetDateTime.now(ZoneId.systemDefault()).withNano(0).format(ISO_FORMAT)

    private fun unquote(raw: String): String {
        val s = raw.trim()
        if (s.isEmpty()) return ""
        if ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'"))) {
            return s.substring(1, s.length - 1)
        }
        return s.replace(Regex("\\s+#.*$"), "").trim()
    }

    fun parse(file: Path, archived: Boolean = false): AgentTrack {
        val raw = Files.readString(file).replace("\r\n", "\n")
        val fallbackSlug = file.fileName.toString().removeSuffix(".md")
        val match = FRONTMATTER_RE.find(raw)
        val fmText = match?.groupValues?.get(1) ?: ""
        val body = match?.groupValues?.get(2) ?: raw

        var track = fallbackSlug
        var title = fallbackSlug.replaceFirstChar { it.uppercase() }
        var owner = "none"
        var status = "idle"
        var updatedAt = Files.getLastModifiedTime(file).toInstant().toString()
        var now = ""
        var waiting = ""
        var blocked = ""
        var blockedOn = ""
        var blockedSince = ""
        var claims = emptyList<String>()
        var sessionAgent = ""
        var sessionTitle = ""
        var sessionId = ""
        var sessionUrl = ""
        var sessionAirId = ""
        val worktrees = mutableListOf<MutableMap<String, String>>()

        var section: String? = null
        var curItem: MutableMap<String, String>? = null

        for (line in fmText.split("\n")) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val indent = line.length - line.trimStart().length
            if (indent == 0) {
                curItem = null
                val kv = KV_RE.matchEntire(trimmed) ?: continue
                val key = kv.groupValues[1]
                val clean = unquote(kv.groupValues[2])
                when {
                    key == "session" && clean.isEmpty() -> section = "session"
                    key == "worktrees" && (clean.isEmpty() || clean == "[]") -> section = "worktrees"
                    else -> {
                        section = null
                        if (clean.isNotEmpty()) {
                            when (key) {
                                "track" -> track = clean
                                "title" -> title = clean
                                "owner" -> owner = clean.lowercase()
                                "status" -> status = clean.lowercase()
                                "updated_at" -> updatedAt = clean
                                "now" -> now = clean
                                "waiting" -> waiting = clean
                                "blocked" -> blocked = clean
                                "blocked_on" -> blockedOn = clean
                                "blocked_since" -> blockedSince = clean
                                "claims" -> claims = clean.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                            }
                        }
                    }
                }
            } else if (section == "session") {
                val kv = KV_RE.matchEntire(trimmed) ?: continue
                val clean = unquote(kv.groupValues[2])
                when (kv.groupValues[1]) {
                    "agent" -> sessionAgent = clean.lowercase()
                    "title" -> sessionTitle = clean
                    "id" -> sessionId = clean
                    "url" -> sessionUrl = clean
                    "air_id" -> sessionAirId = clean
                }
            } else if (section == "worktrees") {
                val itemMatch = LIST_ITEM_RE.matchEntire(trimmed)
                if (itemMatch != null) {
                    curItem = mutableMapOf("path" to "", "branch" to "", "pr" to "")
                    curItem[itemMatch.groupValues[1]] = unquote(itemMatch.groupValues[2])
                    worktrees.add(curItem)
                } else if (curItem != null) {
                    val kv = KV_RE.matchEntire(trimmed)
                    if (kv != null) {
                        curItem[kv.groupValues[1]] = unquote(kv.groupValues[2])
                    }
                }
            }
        }

        val goal = GOAL_RE.find(body)?.groupValues?.get(1)?.trim().orEmpty()
        return AgentTrack(
            track = track,
            title = title,
            owner = owner,
            status = status,
            updatedAt = updatedAt,
            session = TrackSession(sessionAgent, sessionTitle, sessionId, sessionUrl, sessionAirId),
            worktrees = worktrees.map {
                TrackWorktree(
                    path = it["path"].orEmpty().replace("\\", "/"),
                    branch = it["branch"].orEmpty(),
                    pr = it["pr"].orEmpty(),
                )
            },
            goal = goal,
            file = file,
            archived = archived,
            now = now,
            waiting = waiting,
            blocked = blocked,
            blockedOn = blockedOn,
            blockedSince = blockedSince,
            claims = claims,
        )
    }

    fun slugify(name: String): String =
        name.trim().lowercase()
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .ifEmpty { "track" }

    fun createTrack(tracksDir: Path, title: String, owner: String, goal: String, sessionUrl: String = ""): Path {
        Files.createDirectories(tracksDir)
        val slug = slugify(title)
        val file = tracksDir.resolve("$slug.md")
        val now = nowIso()
        val status = if (owner == "none") "idle" else "active"
        val content = buildString {
            appendLine("---")
            appendLine("track: $slug")
            appendLine("title: ${title.trim()}")
            appendLine("owner: ${owner.lowercase()}")
            appendLine("status: $status")
            appendLine("updated_at: $now")
            appendLine("session:")
            appendLine("  agent: ${if (owner == "none") "" else owner.lowercase()}")
            appendLine("  title: ${title.trim()}")
            appendLine("  id: \"\"")
            appendLine("  url: \"$sessionUrl\"")
            appendLine("worktrees: []")
            appendLine("---")
            appendLine()
            appendLine("## Goal")
            appendLine()
            appendLine(goal.trim().ifEmpty { "Describe the goal for ${title.trim()}." })
            appendLine()
            appendLine("## Scope")
            appendLine()
            appendLine("Not agreed yet.")
            appendLine()
            appendLine("## Inbox")
            appendLine()
            appendLine("- None.")
            appendLine()
            appendLine("## Done and verified")
            appendLine()
            appendLine("- ")
            appendLine()
            appendLine("## Next")
            appendLine()
            appendLine("1. ")
            appendLine()
            appendLine("## Pending decisions")
            appendLine()
            appendLine("- None.")
            appendLine()
            appendLine("## Do not repeat")
            appendLine()
            appendLine("- None.")
        }
        Files.writeString(file, content)
        refreshInIde(file)
        return file
    }

    fun updateOwner(file: Path, newOwner: String, sessionUrl: String? = null, airId: String? = null) {
        val raw = Files.readString(file).replace("\r\n", "\n")
        val match = FRONTMATTER_RE.find(raw) ?: return
        var fm = match.groupValues[1]
        val body = match.groupValues[2]
        val now = nowIso()
        val ownerLower = newOwner.lowercase()
        val newStatus = if (ownerLower == "none") "idle" else "active"

        fm = replaceOrAddKey(fm, "owner", ownerLower)
        fm = replaceOrAddKey(fm, "status", newStatus)
        fm = replaceOrAddKey(fm, "updated_at", now)
        if (sessionUrl != null) {
            // The id is of a session of the agent that leaves.
            if (!Regex("^owner: *$ownerLower *$", RegexOption.MULTILINE).containsMatchIn(match.groupValues[1])) {
                fm = replaceOrAddNestedKey(fm, "session", "id", "\"\"")
            }
            fm = replaceOrAddNestedKey(fm, "session", "agent", ownerLower)
            fm = replaceOrAddNestedKey(fm, "session", "url", "\"$sessionUrl\"")
            fm = replaceOrAddNestedKey(fm, "session", "air_id", "\"${airId.orEmpty()}\"")
        }

        val updated = "---\n$fm\n---\n$body"
        Files.writeString(file, updated)
        refreshInIde(file)
    }

    fun clearWaiting(file: Path) = clearReason(file, listOf("waiting"))

    fun clearBlocked(file: Path) = clearReason(file, listOf("blocked", "blocked_on", "blocked_since"))

    private fun clearReason(file: Path, keys: List<String>) {
        val track = parse(file)
        val raw = Files.readString(file).replace("\r\n", "\n")
        val match = FRONTMATTER_RE.find(raw) ?: return
        var fm = keys.fold(match.groupValues[1]) { text, key -> replaceOrAddKey(text, key, "\"\"") }
        val status = when {
            track.waiting.isNotEmpty() && "waiting" !in keys -> "waiting-user"
            track.blocked.isNotEmpty() && "blocked" !in keys -> "blocked"
            else -> "active"
        }
        if (track.status == "waiting-user" || track.status == "blocked") fm = replaceOrAddKey(fm, "status", status)
        Files.writeString(file, "---\n$fm\n---\n${match.groupValues[2]}")
        refreshInIde(file)
    }

    /** Ties the track to one session of [agent], replacing every reference to another one. */
    fun linkSession(file: Path, agent: String, id: String, url: String, airId: String) {
        val raw = Files.readString(file).replace("\r\n", "\n")
        val match = FRONTMATTER_RE.find(raw) ?: return
        var fm = match.groupValues[1]
        for ((key, value) in listOf("agent" to agent.lowercase(), "id" to "\"$id\"", "url" to "\"$url\"", "air_id" to "\"$airId\"")) {
            fm = replaceOrAddNestedKey(fm, "session", key, value)
        }
        Files.writeString(file, "---\n$fm\n---\n${match.groupValues[2]}")
        refreshInIde(file)
    }

    fun updateSessionUrl(file: Path, agent: String, sessionUrl: String, airId: String? = null) {
        if (sessionUrl.isBlank() && airId.isNullOrBlank()) return
        val raw = Files.readString(file).replace("\r\n", "\n")
        val match = FRONTMATTER_RE.find(raw) ?: return
        var fm = match.groupValues[1]
        val body = match.groupValues[2]
        fm = replaceOrAddNestedKey(fm, "session", "agent", agent.lowercase())
        if (sessionUrl.isNotBlank()) {
            fm = replaceOrAddNestedKey(fm, "session", "url", "\"$sessionUrl\"")
        }
        if (!airId.isNullOrBlank()) {
            fm = replaceOrAddNestedKey(fm, "session", "air_id", "\"$airId\"")
        }
        val updated = "---\n$fm\n---\n$body"
        if (updated != raw) {
            Files.writeString(file, updated)
            refreshInIde(file)
        }
    }

    fun renameTrack(file: Path, newTitle: String): Path {
        val raw = Files.readString(file).replace("\r\n", "\n")
        val match = FRONTMATTER_RE.find(raw) ?: return file
        val cleanTitle = newTitle.trim()
        val newSlug = slugify(cleanTitle)
        var fm = match.groupValues[1]
        val body = match.groupValues[2]

        fm = replaceOrAddKey(fm, "track", newSlug)
        fm = replaceOrAddKey(fm, "title", cleanTitle)
        fm = replaceOrAddKey(fm, "updated_at", nowIso())
        fm = replaceOrAddNestedKey(fm, "session", "title", cleanTitle)

        val target = file.parent.resolve("$newSlug.md")
        val updated = "---\n$fm\n---\n$body"
        Files.writeString(target, updated)
        refreshInIde(target)
        if (target != file) {
            Files.deleteIfExists(file)
        }
        return target
    }

    private fun replaceOrAddNestedKey(fm: String, section: String, key: String, value: String): String {
        val lines = fm.split("\n").toMutableList()
        val secIdx = lines.indexOfFirst { it.trim() == "$section:" }
        if (secIdx < 0) return "$fm\n$section:\n  $key: $value"
        var insertAt = secIdx + 1
        var i = secIdx + 1
        while (i < lines.size && (lines[i].startsWith("  ") || lines[i].trim().isEmpty())) {
            if (lines[i].trim().startsWith("$key:")) {
                lines[i] = "  $key: $value"
                return lines.joinToString("\n")
            }
            if (lines[i].startsWith("  ")) insertAt = i + 1
            i++
        }
        lines.add(insertAt, "  $key: $value")
        return lines.joinToString("\n")
    }

    private fun replaceOrAddKey(fm: String, key: String, value: String): String {
        val re = Regex("^$key:.*$", RegexOption.MULTILINE)
        return if (re.containsMatchIn(fm)) {
            re.replaceFirst(fm, "$key: $value")
        } else {
            "$fm\n$key: $value"
        }
    }
}
