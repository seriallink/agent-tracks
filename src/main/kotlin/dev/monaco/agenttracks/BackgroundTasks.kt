package dev.monaco.agenttracks

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.application.ApplicationManager
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Counts the commands and subagents a Claude Code session left running after its turn ended. The tab only says
 * whether a turn is running, so this follows the session's transcript, which records their start and end.
 */
internal object BackgroundTasks {
    private val SESSION_ID = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    private val ENDED = Regex("<task-id>([^<]+)</task-id>(?:(?!<task-id>).)*?<status>")
    private const val REFRESH_MS = 4_000L
    private const val FIRST_READ_BYTES = 16L shl 20

    /** A task whose end was never recorded must not count forever. */
    private val MAX_AGE = Duration.ofHours(3)

    /** Background tasks die with the IDE, which runs the Claude Code process. */
    private val ideStart: Instant = ProcessHandle.current().info().startInstant().orElse(Instant.EPOCH)

    private val sessions = ConcurrentHashMap<String, Session>()

    /** Never blocks: returns the last known count and refreshes it in the background when it is old. */
    fun count(tabPath: String): Int {
        val id = SESSION_ID.find(tabPath)?.value ?: return 0
        val session = sessions.computeIfAbsent(id) { Session() }
        val now = System.currentTimeMillis()
        if (now - session.checkedAt > REFRESH_MS) {
            session.checkedAt = now
            ApplicationManager.getApplication().executeOnPooledThread {
                runCatching { session.refresh(session.file ?: findTranscript(id)?.also { session.file = it } ?: return@executeOnPooledThread) }
            }
        }
        return session.count
    }

    private fun findTranscript(id: String): Path? {
        val home = System.getenv("CLAUDE_CONFIG_DIR")?.let(Paths::get) ?: Paths.get(System.getProperty("user.home"), ".claude")
        val projects = home.resolve("projects")
        if (!Files.isDirectory(projects)) return null
        return Files.list(projects).use { dirs ->
            dirs.map { it.resolve("$id.jsonl") }.filter(Files::isRegularFile).findFirst().orElse(null)
        }
    }

    internal class Session(private val since: Instant = ideStart) {
        @Volatile var checkedAt = 0L
        @Volatile var file: Path? = null
        @Volatile var count = 0
        private val running = LinkedHashMap<String, Instant>()
        private var offset = -1L

        /** Reads what was appended since the last call. */
        @Synchronized
        fun refresh(transcript: Path, now: Instant = Instant.now()) {
            RandomAccessFile(transcript.toFile(), "r").use { input ->
                val size = input.length()
                if (offset < 0 || offset > size) {
                    running.clear()
                    offset = maxOf(0, size - FIRST_READ_BYTES)
                }
                input.seek(offset)
                val bytes = ByteArray((size - offset).toInt())
                input.readFully(bytes)
                // The last line may still be being written.
                val end = bytes.lastIndexOf('\n'.code.toByte()) + 1
                String(bytes, 0, end, Charsets.UTF_8).lineSequence().forEach { read(it, running) }
                offset += end
            }
            running.values.removeIf { it < since || Duration.between(it, now) > MAX_AGE }
            count = running.size
        }
    }

    /** Applies one transcript line to the [running] tasks, by id. */
    fun read(line: String, running: MutableMap<String, Instant>) {
        val starts = "\"backgroundTaskId\"" in line || "\"isAsync\":true" in line
        val stops = "\"TaskStop\"" in line
        if (!starts && !stops && "<task-notification>" !in line) return
        val record = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull() ?: return
        val type = record.text("type")
        if (type == "assistant" && stops) {
            // A task the session stops itself ends without a notification.
            val content = record.getAsJsonObject("message")?.get("content")?.takeIf { it.isJsonArray } ?: return
            content.asJsonArray.map { it.asJsonObject }.filter { it.text("name") == "TaskStop" }
                .forEach { running.remove(it.getAsJsonObject("input")?.text("task_id")) }
            return
        }
        if (type != "user" && type != "queue-operation" && type != "attachment") return
        val result = record.get("toolUseResult")
        if (result == null) {
            // Tool results are left out, since they can quote the notification of another session.
            ENDED.findAll(line).forEach { running.remove(it.groupValues[1]) }
            return
        }
        if (!result.isJsonObject) return
        val fields = result.asJsonObject
        val id = fields.text("backgroundTaskId").ifEmpty {
            if (fields.get("isAsync")?.asBoolean == true) fields.text("agentId") else ""
        }
        val at = runCatching { Instant.parse(record.text("timestamp")) }.getOrNull() ?: return
        if (id.isNotEmpty()) running[id] = at
    }

    private fun JsonObject.text(key: String): String = get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
}
