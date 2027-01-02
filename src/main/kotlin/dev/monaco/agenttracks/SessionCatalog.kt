package dev.monaco.agenttracks

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.name

/** A conversation an agent keeps on disk. [automatic] ones were not opened by the user, such as review runs. */
internal data class AgentSession(
    val agent: String,
    val id: String,
    val title: String,
    val updated: Instant,
    val automatic: Boolean,
)

/** Lists the Claude Code and Codex sessions of a workspace, from the files those agents write. */
internal object SessionCatalog {
    private const val HEAD_BYTES = 256 * 1024
    private const val TAIL_BYTES = 1024 * 1024

    /** A session with no title and one prompt that grew past this was still worked in. */
    private const val SMALL_FILE = 2L * 1024 * 1024
    private const val TITLE_LENGTH = 80

    val SESSION_ID = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    private val CUSTOM_TITLE = Regex(""""customTitle":"((?:[^"\\]|\\.)*)"""")
    private val AI_TITLE = Regex(""""aiTitle":"((?:[^"\\]|\\.)*)"""")
    private val CWD = Regex(""""cwd":"((?:[^"\\]|\\.)*)"""")
    private val ORIGINATOR = Regex(""""originator":"([^"]*)"""")
    private val COMMAND = Regex("<command-name>([^<]*)</command-name>")
    private val COMMAND_ARGS = Regex("<command-args>([^<]*)</command-args>")
    private val CONTEXT_BLOCK = Regex("<(ide_opened_file|ide_selection|system-reminder)>[\\s\\S]*?</\\1>")

    private class Cached(val stamp: String, val session: AgentSession?)

    /** Every open project shares this cache, and a Codex session is null for all workspaces but its own. */
    private data class Key(val file: Path, val scope: Path)

    private val cache = ConcurrentHashMap<Key, Cached>()

    /** Reads files, so call it in the background. Newest first. */
    fun list(
        scope: Path,
        claudeHome: Path = home("CLAUDE_CONFIG_DIR", ".claude"),
        codexHome: Path = home("CODEX_HOME", ".codex"),
    ): List<AgentSession> {
        val sessions = mutableListOf<AgentSession>()
        val projects = claudeHome.resolve("projects")
        if (projects.isDirectory()) {
            // Claude Code names a project folder after its path, with every other character as "-".
            val prefix = scope.toString().replace(Regex("[^A-Za-z0-9]"), "-").lowercase()
            Files.list(projects).use { dirs ->
                dirs.filter { it.isDirectory() && it.name.lowercase().startsWith(prefix) }.toList()
            }.forEach { dir ->
                Files.list(dir).use { files -> files.filter { it.extension == "jsonl" }.toList() }
                    .forEach { file -> cached(file, scope) { readClaude(file) }?.let(sessions::add) }
            }
        }
        val rollouts = codexHome.resolve("sessions")
        if (rollouts.isDirectory()) {
            val names = codexNames(codexHome.resolve("session_index.jsonl"))
            Files.walk(rollouts).use { files ->
                files.filter { it.name.startsWith("rollout-") && it.extension == "jsonl" }.toList()
            }.forEach { file -> cached(file, scope) { readCodex(file, scope) }?.let { sessions.add(it.copy(title = names[it.id] ?: it.title)) } }
        }
        return sessions.sortedByDescending { it.updated }
    }

    /** The file of a Claude Code session, in whichever project it was started; null when [id] is not one. */
    fun claudeTranscript(id: String, claudeHome: Path = home("CLAUDE_CONFIG_DIR", ".claude")): Path? {
        val projects = claudeHome.resolve("projects")
        if (!SESSION_ID.matches(id) || !projects.isDirectory()) return null
        return Files.list(projects).use { dirs ->
            dirs.map { it.resolve("$id.jsonl") }.filter(Files::isRegularFile).findFirst().orElse(null)
        }
    }

    private fun home(variable: String, folder: String): Path =
        System.getenv(variable)?.let(Paths::get) ?: Paths.get(System.getProperty("user.home"), folder)

    private fun cached(file: Path, scope: Path, read: () -> AgentSession?): AgentSession? {
        val key = Key(file, scope)
        val stamp = runCatching { "${Files.getLastModifiedTime(file)}:${Files.size(file)}" }.getOrNull() ?: return null
        cache[key]?.takeIf { it.stamp == stamp }?.let { return it.session }
        val session = runCatching(read).getOrElse { return null }
        cache[key] = Cached(stamp, session)
        return session
    }

    fun readClaude(file: Path): AgentSession? {
        val size = Files.size(file)
        val head = read(file, 0, HEAD_BYTES)
        val tail = if (size > HEAD_BYTES) read(file, maxOf(HEAD_BYTES.toLong(), size - TAIL_BYTES), TAIL_BYTES) else ""
        fun last(pattern: Regex) = (pattern.findAll(tail).lastOrNull() ?: pattern.findAll(head).lastOrNull())
            ?.let { unescape(it.groupValues[1]) }?.trim().orEmpty()

        val prompts = head.lineSequence()
            .filter { it.startsWith("{\"parentUuid\"") && "\"type\":\"user\"" in it }
            .mapNotNull { line -> runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull() }
            .filter { !it.flag("isMeta") && !it.flag("isSidechain") && !it.has("toolUseResult") }
            .map { text(it.getAsJsonObject("message")?.get("content")) }
            .filter { it.isNotBlank() && !it.trimStart().startsWith("<local-command") && !it.trimStart().startsWith("<task-notification") }
            .toList()
        val title = last(CUSTOM_TITLE).ifEmpty { last(AI_TITLE) }
        return AgentSession(
            agent = "claude",
            id = file.name.removeSuffix(".jsonl"),
            title = title.ifEmpty { prompts.firstOrNull()?.let(::promptAsTitle).orEmpty() }.ifEmpty { "(empty)" },
            updated = Files.getLastModifiedTime(file).toInstant(),
            automatic = title.isEmpty() && prompts.size <= 1 && size < SMALL_FILE,
        )
    }

    /**
     * Null for a session of another workspace, for the thread of a subagent, and for the copy the Codex app
     * makes of a session of another agent, which is listed as that agent's.
     */
    fun readCodex(file: Path, scope: Path): AgentSession? {
        val head = read(file, 0, HEAD_BYTES)
        if ("\"parent_thread_id\":\"" in head || "\"turn_id\":\"external-import-turn-" in head) return null
        val cwd = CWD.find(head)?.let { unescape(it.groupValues[1]) } ?: return null
        if (!inScope(cwd, scope)) return null
        val prompt = head.lineSequence()
            .filter { "\"UserMessage\"" in it }
            .mapNotNull { line -> runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull() }
            .map { text(it.getAsJsonObject("payload")?.getAsJsonObject("item")?.get("content")) }
            .firstOrNull { it.isNotBlank() }
        return AgentSession(
            agent = "codex",
            id = SESSION_ID.findAll(file.name).lastOrNull()?.value ?: file.name,
            title = prompt?.let(::promptAsTitle).orEmpty().ifEmpty { "(untitled)" },
            updated = Files.getLastModifiedTime(file).toInstant(),
            automatic = ORIGINATOR.find(head)?.groupValues?.get(1) == "codex_exec",
        )
    }

    private fun inScope(cwd: String, scope: Path): Boolean {
        val folder = cwd.replace('\\', '/').trimEnd('/').lowercase()
        val root = scope.toString().replace('\\', '/').trimEnd('/').lowercase()
        return folder == root || folder.startsWith("$root/")
    }

    private fun codexNames(index: Path): Map<String, String> = runCatching {
        Files.readAllLines(index).mapNotNull { line ->
            val entry = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull() ?: return@mapNotNull null
            val name = entry.get("thread_name")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            if (name.isBlank()) null else entry.get("id").asString to name
        }.toMap()
    }.getOrDefault(emptyMap())

    /** What a session without a name is listed as: its first prompt, without the context the IDE adds. */
    fun promptAsTitle(prompt: String): String {
        val command = COMMAND.find(prompt)?.groupValues?.get(1)
        val text = if (command != null) {
            "$command ${COMMAND_ARGS.find(prompt)?.groupValues?.get(1).orEmpty()}"
        } else {
            prompt.replace(CONTEXT_BLOCK, " ")
        }.replace(Regex("\\s+"), " ").trim()
        return if (text.length > TITLE_LENGTH) text.take(TITLE_LENGTH - 1) + "…" else text
    }

    /**
     * The track a session belongs to. [linkedIds] has, for each track slug, the session ids found through what the
     * track stores besides `session.id`: the tab it opened and its Air session. A track that shares only its
     * title with a session owns it when nothing ties the track to another session.
     */
    fun trackOf(session: AgentSession, tracks: List<AgentTrack>, linkedIds: Map<String, Set<String>>): AgentTrack? {
        val mine = tracks.filter { !it.archived && it.owner == session.agent }
        fun ids(track: AgentTrack) = linkedIds[track.track].orEmpty() + listOf(track.session.id).filter { SESSION_ID.matches(it) }
        return mine.firstOrNull { session.id in ids(it) }
            ?: mine.firstOrNull { it.title.equals(session.title, ignoreCase = true) && ids(it).isEmpty() }
    }

    /** Air's own ids of the sessions it opened, by the agent's session id. */
    fun airLocalIds(airConfig: Path): Map<String, String> {
        val folder = airConfig.resolve("session-identities")
        if (!folder.isDirectory()) return emptyMap()
        val result = mutableMapOf<String, String>()
        Files.list(folder).use { dirs -> dirs.map { it.resolve("session-identities.json") }.filter(Files::isRegularFile).toList() }
            .forEach { file ->
                runCatching {
                    val registrations = JsonParser.parseString(Files.readString(file)).asJsonObject.getAsJsonArray("registrations")
                    for (entry in registrations.map { it.asJsonObject }) {
                        val sessionId = entry.getAsJsonObject("currentAgentIdentity")?.get("sessionId")?.asString ?: continue
                        result[sessionId] = entry.get("localSessionId").asString
                    }
                }
            }
        return result
    }

    private fun read(file: Path, from: Long, maxBytes: Int): String = RandomAccessFile(file.toFile(), "r").use { input ->
        val bytes = ByteArray(minOf(maxBytes.toLong(), input.length() - from).coerceAtLeast(0).toInt())
        input.seek(from)
        input.readFully(bytes)
        String(bytes, Charsets.UTF_8)
    }

    private fun unescape(raw: String): String =
        runCatching { JsonParser.parseString("\"$raw\"").asString }.getOrDefault(raw)

    private fun JsonObject.flag(key: String): Boolean =
        get(key)?.takeIf { it.isJsonPrimitive }?.asBoolean == true

    private fun text(content: JsonElement?): String = when {
        content == null -> ""
        content.isJsonPrimitive -> content.asString
        content.isJsonArray -> content.asJsonArray.filter { it.isJsonObject }.map { it.asJsonObject }
            .mapNotNull { it.get("text")?.takeIf { text -> text.isJsonPrimitive }?.asString }.joinToString(" ")
        else -> ""
    }
}
