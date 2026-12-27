package dev.monaco.agenttracks

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.diagnostic.Logger
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

data class ExtractedTurn(
    val role: String, // "user" or "assistant"
    val text: String,
    val timestamp: String = "",
)

data class ExtractedSessionContext(
    val agent: String,
    val sourceFile: String,
    val title: String,
    val turns: List<ExtractedTurn>,
)

/**
 * Extracts recent clean conversation turns from the previous agent's local session log
 * (Claude Code, Codex, Antigravity, or GitHub Copilot) and writes `.agents/tracks/<slug>.context.md`
 * so the incoming agent can continue directly from the real conversation without requiring `/track save`.
 */
object SessionContextExtractor {
    private val LOG = Logger.getInstance(SessionContextExtractor::class.java)
    private val TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US)
        .withZone(ZoneId.systemDefault())

    private const val MAX_TURNS = 8
    private const val MAX_USER_CHARS = 1800
    private const val MAX_ASSISTANT_CHARS = 2600
    private const val MAX_TAIL_BYTES = 4 * 1024 * 1024 // 4 MB tail read

    fun exportContextForSwitch(
        projectBasePath: String?,
        track: AgentTrack,
        previousOwner: String,
        nextOwner: String,
    ): Path? {
        val prev = previousOwner.trim().lowercase()
        if (prev.isBlank() || prev == "none" || prev == nextOwner.trim().lowercase()) return null

        val extracted = runCatching {
            extractForAgent(prev, projectBasePath, track)
        }.onFailure { err ->
            LOG.warn("AgentTracks: failed to extract context from $prev for '${track.title}'", err)
        }.getOrNull() ?: return null

        if (extracted.turns.isEmpty()) return null

        val contextFile = track.file.parent.resolve("${track.track}.context.md")
        val markdown = renderContextMarkdown(track, extracted, nextOwner)
        runCatching { Files.writeString(contextFile, markdown) }.onFailure { err ->
            LOG.warn("AgentTracks: failed to write $contextFile", err)
            return null
        }
        return contextFile
    }

    internal fun renderContextMarkdown(
        track: AgentTrack,
        ctx: ExtractedSessionContext,
        nextOwner: String,
        now: Instant = Instant.now(),
    ): String = buildString {
        appendLine("# Handoff Context: ${track.title}")
        appendLine()
        appendLine("- **Track:** `${track.track}`")
        appendLine("- **Handed off from:** ${AgentInfo.labelFor(ctx.agent)} -> ${AgentInfo.labelFor(nextOwner)}")
        appendLine("- **Exported at:** ${TIME_FMT.format(now)}")
        if (ctx.title.isNotBlank()) appendLine("- **Previous session title:** ${ctx.title}")
        if (ctx.sourceFile.isNotBlank()) appendLine("- **Source log:** `${ctx.sourceFile.replace("\\", "/")}`")
        appendLine()
        appendLine("## Recent conversation turns")
        appendLine()
        for (turn in ctx.turns.takeLast(MAX_TURNS * 2)) {
            val heading = if (turn.role == "user") "### User" else "### Assistant (${AgentInfo.labelFor(ctx.agent)})"
            val ts = turn.timestamp.take(16).replace("T", " ")
            if (ts.isNotBlank()) appendLine("$heading [$ts]") else appendLine(heading)
            appendLine()
            val limit = if (turn.role == "user") MAX_USER_CHARS else MAX_ASSISTANT_CHARS
            appendLine(clip(turn.text.trim(), limit))
            appendLine()
        }
    }

    private fun extractForAgent(agent: String, projectBasePath: String?, track: AgentTrack): ExtractedSessionContext? {
        val home = Path.of(System.getProperty("user.home"))
        return when (agent) {
            "claude" -> extractClaude(home, projectBasePath, track)
            "codex" -> extractCodex(home, projectBasePath, track)
            "antigravity" -> extractAntigravity(home, projectBasePath, track)
            "copilot" -> extractCopilot(home, projectBasePath, track)
            else -> null
        }
    }

    private fun candidateNames(track: AgentTrack): List<String> = listOfNotNull(
        track.session.title.takeIf { it.isNotBlank() },
        track.title.takeIf { it.isNotBlank() },
        track.track.takeIf { it.isNotBlank() },
    ).map { it.trim().lowercase() }.distinct()

    private fun extractClaude(home: Path, projectBasePath: String?, track: AgentTrack): ExtractedSessionContext? {
        val claudeHome = System.getenv("CLAUDE_CONFIG_DIR")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
            ?: home.resolve(".claude")
        val projectsDir = claudeHome.resolve("projects")
        if (!Files.isDirectory(projectsDir)) return null

        val scopePrefix = projectBasePath?.replace(Regex("[^A-Za-z0-9]"), "-")?.lowercase().orEmpty()
        val names = candidateNames(track)
        val wantedId = track.session.id.trim().lowercase()

        data class Hit(val file: Path, val title: String, val score: Int, val mtime: Long)
        val hits = mutableListOf<Hit>()

        Files.list(projectsDir).use { dirs ->
            dirs.filter { Files.isDirectory(it) }.forEach { dir ->
                val dirName = dir.fileName.toString().lowercase()
                if (scopePrefix.isNotBlank() && !dirName.startsWith(scopePrefix) && !scopePrefix.startsWith(dirName)) {
                    return@forEach
                }
                Files.list(dir).use { files ->
                    files.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".jsonl") }.forEach { f ->
                        val id = f.fileName.toString().removeSuffix(".jsonl").lowercase()
                        val mtime = runCatching { Files.getLastModifiedTime(f).toMillis() }.getOrDefault(0L)
                        if (wantedId.isNotBlank() && id.startsWith(wantedId)) {
                            hits.add(Hit(f, track.title, 100, mtime))
                            return@forEach
                        }
                        val tail = runCatching { readTailUtf8(f, 512 * 1024) }.getOrDefault("")
                        val custom = Regex("\"customTitle\":\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(tail).lastOrNull()?.groupValues?.get(1)
                        val ai = Regex("\"aiTitle\":\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(tail).lastOrNull()?.groupValues?.get(1)
                        val title = unescapeJsonString(custom ?: ai ?: "")
                        if (title.isNotBlank() && TabNavigator.matchesTrackTitle(title, names)) {
                            hits.add(Hit(f, title, 80, mtime))
                        }
                    }
                }
            }
        }

        val best = hits.maxWithOrNull(compareBy<Hit> { it.score }.thenBy { it.mtime }) ?: return null
        val tail = runCatching { readTailUtf8(best.file, MAX_TAIL_BYTES) }.getOrDefault("")
        val turns = parseClaudeTurns(tail)
        return ExtractedSessionContext("claude", best.file.toString(), best.title, turns)
    }

    internal fun parseClaudeTurns(jsonl: String): List<ExtractedTurn> {
        val turns = mutableListOf<ExtractedTurn>()
        for (line in jsonl.lineSequence()) {
            if (line.isBlank()) continue
            val obj = parseJsonObj(line) ?: continue
            if (obj.get("isSidechain")?.asBooleanOrFalse() == true) continue
            val type = obj.get("type")?.asStringOrEmpty() ?: continue
            val ts = obj.get("timestamp")?.asStringOrEmpty().orEmpty()

            if (type == "user" && obj.get("isMeta")?.asBooleanOrFalse() != true) {
                val content = obj.getAsJsonObject("message")?.get("content") ?: continue
                if (content.isJsonArray && content.asJsonArray.any { it.isJsonObject && it.asJsonObject.get("type")?.asStringOrEmpty() == "tool_result" }) {
                    continue
                }
                val text = extractTextContent(content).trim()
                if (text.isEmpty() || text.startsWith("<local-command") || text.startsWith("<command-") || text.startsWith("<system-reminder")) {
                    continue
                }
                turns.add(ExtractedTurn("user", text, ts))
            } else if (type == "assistant") {
                val content = obj.getAsJsonObject("message")?.get("content") ?: continue
                val text = extractTextContent(content).trim()
                if (text.isNotEmpty()) {
                    mergeOrAddAssistant(turns, text, ts)
                }
            }
        }
        return turns.takeLast(MAX_TURNS * 2)
    }

    private fun extractCodex(home: Path, projectBasePath: String?, track: AgentTrack): ExtractedSessionContext? {
        val codexHome = System.getenv("CODEX_HOME")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
            ?: home.resolve(".codex")
        val sessionsDir = codexHome.resolve("sessions")
        if (!Files.isDirectory(sessionsDir)) return null

        val indexTitles = mutableMapOf<String, String>()
        val idxFile = codexHome.resolve("session_index.jsonl")
        if (Files.isRegularFile(idxFile)) {
            runCatching { Files.readAllLines(idxFile) }.getOrDefault(emptyList()).forEach { line ->
                val obj = parseJsonObj(line) ?: return@forEach
                val id = obj.get("id")?.asStringOrEmpty().orEmpty()
                val name = obj.get("thread_name")?.asStringOrEmpty().orEmpty()
                if (id.isNotBlank() && name.isNotBlank()) indexTitles[id] = name
            }
        }

        val normBase = projectBasePath?.replace("\\", "/")?.lowercase().orEmpty()
        val names = candidateNames(track)
        val wantedId = track.session.id.trim().lowercase()

        data class Hit(val file: Path, val title: String, val score: Int, val mtime: Long)
        val hits = mutableListOf<Hit>()

        Files.walk(sessionsDir).use { stream ->
            stream.filter {
                Files.isRegularFile(it) &&
                    it.fileName.toString().startsWith("rollout-") &&
                    it.fileName.toString().endsWith(".jsonl")
            }.forEach { f ->
                val fname = f.fileName.toString()
                val id = Regex("([0-9a-f]{8}-[0-9a-f-]{27})\\.jsonl$").find(fname)?.groupValues?.get(1) ?: ""
                val title = indexTitles[id].orEmpty()
                val mtime = runCatching { Files.getLastModifiedTime(f).toMillis() }.getOrDefault(0L)

                val score = when {
                    wantedId.isNotBlank() && id.lowercase().startsWith(wantedId) -> 100
                    title.isNotBlank() && TabNavigator.matchesTrackTitle(title, names) -> 80
                    else -> 0
                }
                if (score == 0) return@forEach

                if (normBase.isNotBlank()) {
                    val head = runCatching { readHeadUtf8(f, 64 * 1024) }.getOrDefault("")
                    val cwd = Regex("\"cwd\":\"((?:[^\"\\\\]|\\\\.)*)\"").find(head)?.groupValues?.get(1)
                        ?.let { unescapeJsonString(it).replace("\\", "/").lowercase() }.orEmpty()
                    if (cwd.isNotBlank() && !cwd.startsWith(normBase) && !normBase.startsWith(cwd)) {
                        return@forEach
                    }
                }
                hits.add(Hit(f, title.ifBlank { track.title }, score, mtime))
            }
        }

        val best = hits.maxWithOrNull(compareBy<Hit> { it.score }.thenBy { it.mtime }) ?: return null
        val tail = runCatching { readTailUtf8(best.file, MAX_TAIL_BYTES) }.getOrDefault("")
        val turns = parseCodexTurns(tail)
        return ExtractedSessionContext("codex", best.file.toString(), best.title, turns)
    }

    internal fun parseCodexTurns(jsonl: String): List<ExtractedTurn> {
        val turns = mutableListOf<ExtractedTurn>()
        for (line in jsonl.lineSequence()) {
            if (line.isBlank()) continue
            val obj = parseJsonObj(line) ?: continue
            val type = obj.get("type")?.asStringOrEmpty() ?: continue
            val ts = obj.get("timestamp")?.asStringOrEmpty().orEmpty()
            val payload = obj.getAsJsonObject("payload") ?: continue

            if (type == "event_msg" && payload.get("type")?.asStringOrEmpty() == "item_completed") {
                val item = payload.getAsJsonObject("item") ?: continue
                if (item.get("type")?.asStringOrEmpty() == "UserMessage") {
                    val text = extractTextContent(item.get("content")).trim()
                    if (text.isNotEmpty()) turns.add(ExtractedTurn("user", text, ts))
                }
            } else if (type == "response_item" &&
                payload.get("type")?.asStringOrEmpty() == "message" &&
                payload.get("role")?.asStringOrEmpty() == "assistant"
            ) {
                val text = extractTextContent(payload.get("content")).trim()
                if (text.isNotEmpty()) mergeOrAddAssistant(turns, text, ts)
            }
        }
        return turns.takeLast(MAX_TURNS * 2)
    }

    private fun extractCopilot(home: Path, projectBasePath: String?, track: AgentTrack): ExtractedSessionContext? {
        val stateDir = home.resolve(".copilot").resolve("session-state")
        if (!Files.isDirectory(stateDir)) return null

        val normBase = projectBasePath?.replace("\\", "/")?.lowercase().orEmpty()
        val names = candidateNames(track)
        val wantedId = track.session.id.trim().lowercase()

        data class Hit(val eventsFile: Path, val title: String, val score: Int, val mtime: Long)
        val hits = mutableListOf<Hit>()

        Files.list(stateDir).use { dirs ->
            dirs.filter { Files.isDirectory(it) && !it.fileName.toString().startsWith(".") }.forEach { dir ->
                val eventsFile = dir.resolve("events.jsonl")
                if (!Files.isRegularFile(eventsFile)) return@forEach
                val wsFile = dir.resolve("workspace.yaml")
                val wsText = if (Files.isRegularFile(wsFile)) runCatching { Files.readString(wsFile) }.getOrDefault("") else ""
                val wsId = Regex("^id:\\s*(.+)$", RegexOption.MULTILINE).find(wsText)?.groupValues?.get(1)?.trim().orEmpty()
                val wsCwd = Regex("^(?:cwd|git_root):\\s*(.+)$", RegexOption.MULTILINE).find(wsText)?.groupValues?.get(1)
                    ?.trim()?.replace("\\", "/")?.lowercase().orEmpty()
                val wsName = Regex("^name:\\s*(.+)$", RegexOption.MULTILINE).find(wsText)?.groupValues?.get(1)?.trim().orEmpty()

                if (normBase.isNotBlank() && wsCwd.isNotBlank() && !wsCwd.startsWith(normBase) && !normBase.startsWith(wsCwd)) {
                    return@forEach
                }

                val mtime = runCatching { Files.getLastModifiedTime(eventsFile).toMillis() }.getOrDefault(0L)
                val score = when {
                    wantedId.isNotBlank() && wsId.lowercase().startsWith(wantedId) -> 100
                    wsName.isNotBlank() && TabNavigator.matchesTrackTitle(wsName, names) -> 80
                    wsName.isNotBlank() && names.any { wsName.lowercase().contains(it) } -> 50
                    else -> 0
                }
                if (score > 0) {
                    hits.add(Hit(eventsFile, wsName.ifBlank { track.title }, score, mtime))
                }
            }
        }

        val best = hits.maxWithOrNull(compareBy<Hit> { it.score }.thenBy { it.mtime }) ?: return null
        val tail = runCatching { readTailUtf8(best.eventsFile, MAX_TAIL_BYTES) }.getOrDefault("")
        val turns = parseCopilotTurns(tail)
        return ExtractedSessionContext("copilot", best.eventsFile.toString(), best.title, turns)
    }

    internal fun parseCopilotTurns(jsonl: String): List<ExtractedTurn> {
        val turns = mutableListOf<ExtractedTurn>()
        for (line in jsonl.lineSequence()) {
            if (line.isBlank()) continue
            val obj = parseJsonObj(line) ?: continue
            val type = obj.get("type")?.asStringOrEmpty() ?: continue
            val ts = obj.get("timestamp")?.asStringOrEmpty().orEmpty()
            val data = obj.getAsJsonObject("data") ?: continue

            if (type == "user.message") {
                val text = data.get("content")?.asStringOrEmpty()?.trim().orEmpty()
                if (text.isNotEmpty()) turns.add(ExtractedTurn("user", text, ts))
            } else if (type == "assistant.message") {
                val content = data.get("content")?.asStringOrEmpty()?.trim().orEmpty()
                if (content.isNotEmpty()) {
                    mergeOrAddAssistant(turns, content, ts)
                } else {
                    // Also check task_complete toolRequest summary if assistant.message content is empty
                    val reqs = data.getAsJsonArray("toolRequests") ?: continue
                    for (el in reqs) {
                        val req = el.asJsonObjectOrNull() ?: continue
                        if (req.get("name")?.asStringOrEmpty() == "task_complete") {
                            val summary = req.getAsJsonObject("arguments")?.get("summary")?.asStringOrEmpty()?.trim().orEmpty()
                            if (summary.isNotEmpty()) mergeOrAddAssistant(turns, summary, ts)
                        }
                    }
                }
            }
        }
        return turns.takeLast(MAX_TURNS * 2)
    }

    private fun extractAntigravity(home: Path, projectBasePath: String?, track: AgentTrack): ExtractedSessionContext? {
        val brainDir = home.resolve(".gemini").resolve("antigravity-cli").resolve("brain")
        if (!Files.isDirectory(brainDir)) return null

        val normBase = projectBasePath?.replace("\\", "/")?.lowercase().orEmpty()
        val names = candidateNames(track)
        val wantedId = track.session.id.trim().lowercase()

        data class Hit(val file: Path, val score: Int, val mtime: Long)
        val hits = mutableListOf<Hit>()

        // Scan recent conversations (newest 25 by mtime)
        val candidates = mutableListOf<Pair<Path, Long>>()
        Files.list(brainDir).use { dirs ->
            dirs.filter { Files.isDirectory(it) }.forEach { dir ->
                val log = dir.resolve(".system_generated").resolve("logs").resolve("transcript.jsonl")
                if (Files.isRegularFile(log)) {
                    val mtime = runCatching { Files.getLastModifiedTime(log).toMillis() }.getOrDefault(0L)
                    candidates.add(log to mtime)
                }
            }
        }

        for ((log, mtime) in candidates.sortedByDescending { it.second }.take(25)) {
            val convId = log.parent.parent.parent.fileName.toString().lowercase()
            if (wantedId.isNotBlank() && convId.startsWith(wantedId)) {
                hits.add(Hit(log, 100, mtime))
                continue
            }
            val head = runCatching { readHeadUtf8(log, 32 * 1024) }.getOrDefault("").lowercase()
            val tail = runCatching { readTailUtf8(log, 64 * 1024) }.getOrDefault("").lowercase()
            val sample = "$head\n$tail"

            val matchesTrack = names.any { n ->
                sample.contains("/track take $n") ||
                    sample.contains("/track save $n") ||
                    sample.contains("/handoff take $n") ||
                    sample.contains("/handoff save $n") ||
                    sample.contains(".agents/tracks/$n.md") ||
                    sample.contains("tracks/$n.md")
            }
            val matchesRepo = normBase.isBlank() || sample.contains(normBase)
            if (matchesTrack && matchesRepo) {
                hits.add(Hit(log, 80, mtime))
            }
        }

        val best = hits.maxWithOrNull(compareBy<Hit> { it.score }.thenBy { it.mtime }) ?: return null
        val tail = runCatching { readTailUtf8(best.file, MAX_TAIL_BYTES) }.getOrDefault("")
        val turns = parseAntigravityTurns(tail)
        return ExtractedSessionContext("antigravity", best.file.toString(), track.title, turns)
    }

    internal fun parseAntigravityTurns(jsonl: String): List<ExtractedTurn> {
        val turns = mutableListOf<ExtractedTurn>()
        val userReqRe = Regex("<USER_REQUEST>\\s*([\\s\\S]*?)\\s*</USER_REQUEST>")
        for (line in jsonl.lineSequence()) {
            if (line.isBlank()) continue
            val obj = parseJsonObj(line) ?: continue
            val type = obj.get("type")?.asStringOrEmpty() ?: continue
            val ts = obj.get("created_at")?.asStringOrEmpty().orEmpty()

            if (type == "USER_INPUT") {
                val raw = obj.get("content")?.asStringOrEmpty().orEmpty()
                val clean = (userReqRe.find(raw)?.groupValues?.get(1) ?: raw).trim()
                if (clean.isNotEmpty() && !clean.startsWith("<SYSTEM_MESSAGE>")) {
                    turns.add(ExtractedTurn("user", clean, ts))
                }
            } else if (type == "PLANNER_RESPONSE") {
                val content = obj.get("content")?.asStringOrEmpty()?.trim().orEmpty()
                if (content.isNotEmpty()) {
                    mergeOrAddAssistant(turns, content, ts)
                }
            }
        }
        return turns.takeLast(MAX_TURNS * 2)
    }

    private fun mergeOrAddAssistant(turns: MutableList<ExtractedTurn>, text: String, ts: String) {
        val last = turns.lastOrNull()
        if (last != null && last.role == "assistant") {
            // Keep the latest substantive assistant reply for that turn
            turns[turns.lastIndex] = ExtractedTurn("assistant", text, ts.ifBlank { last.timestamp })
        } else {
            turns.add(ExtractedTurn("assistant", text, ts))
        }
    }

    private fun extractTextContent(el: JsonElement?): String {
        if (el == null || el.isJsonNull) return ""
        if (el.isJsonPrimitive) return el.asString
        if (el.isJsonArray) {
            return el.asJsonArray.mapNotNull { item ->
                val obj = item.asJsonObjectOrNull() ?: return@mapNotNull null
                val t = obj.get("type")?.asStringOrEmpty().orEmpty()
                if (t == "text" || t == "input_text" || t == "output_text" || t.isEmpty()) {
                    obj.get("text")?.asStringOrEmpty()
                } else null
            }.joinToString("\n")
        }
        return ""
    }

    private fun parseJsonObj(line: String): JsonObject? =
        runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull()

    private fun JsonElement.asStringOrEmpty(): String? =
        if (isJsonPrimitive) runCatching { asString }.getOrNull() else null

    private fun JsonElement.asBooleanOrFalse(): Boolean =
        if (isJsonPrimitive) runCatching { asBoolean }.getOrDefault(false) else false

    private fun JsonElement.asJsonObjectOrNull(): JsonObject? =
        if (isJsonObject) asJsonObject else null

    private fun unescapeJsonString(raw: String): String =
        runCatching { JsonParser.parseString("\"$raw\"").asString }.getOrDefault(raw)

    private fun clip(text: String, maxChars: Int): String =
        if (text.length <= maxChars) text else text.take(maxChars) + "\n[... truncated ${text.length - maxChars} chars]"

    private fun readHeadUtf8(file: Path, maxBytes: Int): String {
        val size = Files.size(file).coerceAtMost(maxBytes.toLong()).toInt()
        val buf = ByteArray(size)
        Files.newByteChannel(file).use { ch ->
            val bb = ByteBuffer.wrap(buf)
            while (bb.hasRemaining()) {
                if (ch.read(bb) <= 0) break
            }
        }
        return String(buf, Charsets.UTF_8)
    }

    private fun readTailUtf8(file: Path, maxBytes: Int): String {
        val size = Files.size(file)
        val start = (size - maxBytes).coerceAtLeast(0L)
        val len = (size - start).toInt()
        val buf = ByteArray(len)
        Files.newByteChannel(file).use { ch ->
            ch.position(start)
            val bb = ByteBuffer.wrap(buf)
            while (bb.hasRemaining()) {
                if (ch.read(bb) <= 0) break
            }
        }
        return String(buf, Charsets.UTF_8)
    }
}
