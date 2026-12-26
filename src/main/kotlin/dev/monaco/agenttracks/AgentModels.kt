package dev.monaco.agenttracks

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.diagnostic.Logger
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

data class AgentModel(val id: String, val label: String) {
    override fun toString(): String = label
}

/** Lists the models each agent offers, from its own CLI or local catalog. */
internal object AgentModels {
    private val LOG = Logger.getInstance(AgentModels::class.java)
    private val MAX_AGE_NANOS = TimeUnit.HOURS.toNanos(1)
    private const val TIMEOUT_SECONDS = 20L
    private val EFFORT_SUFFIX = Regex("-(low|medium|high|xhigh|max)$")

    private class Entry(val models: List<AgentModel>, val loadedAt: Long)

    private val cache = ConcurrentHashMap<String, Entry>()

    /** Runs the agent's CLI, so call it in the background. Returns an empty list when it cannot tell. */
    fun load(agent: String): List<AgentModel> {
        cache[agent]?.takeIf { System.nanoTime() - it.loadedAt < MAX_AGE_NANOS }?.let { return it.models }
        val models = runCatching {
            when (agent) {
                "claude" -> parseClaude(
                    run(
                        listOf("claude", "-p", "--input-format", "stream-json", "--output-format", "stream-json", "--verbose"),
                        input = """{"type":"control_request","request_id":"models","request":{"subtype":"initialize"}}""",
                        lastLine = { it.contains("\"control_response\"") },
                    ),
                )
                "codex" -> parseCodex(File(codexHome(), "models_cache.json").readText())
                "antigravity" -> parseAntigravity(run(listOf("agy", "models")))
                "copilot" -> parseCopilot(run(listOf("copilot", "help", "config")))
                else -> emptyList()
            }
        }.onFailure { err -> LOG.info("AgentTracks: could not list the models of $agent: $err") }.getOrDefault(emptyList())
        if (models.isNotEmpty()) cache[agent] = Entry(models, System.nanoTime())
        return models
    }

    /**
     * The Claude Code plugin can save its "Default" choice as `"model": "default"` in the user settings, which
     * Claude Code refuses for every new session. Returns the /model argument that repairs a session then.
     */
    fun claudeDefaultOverride(): String? {
        val home = System.getenv("CLAUDE_CONFIG_DIR") ?: File(System.getProperty("user.home"), ".claude").path
        return claudeDefaultOverride(runCatching { File(home, "settings.json").readText() }.getOrDefault(""))
    }

    fun claudeDefaultOverride(settings: String): String? = runCatching {
        "default".takeIf { JsonParser.parseString(settings).asJsonObject.text("model") == it }
    }.getOrNull()

    private fun codexHome(): String =
        System.getenv("CODEX_HOME") ?: File(System.getProperty("user.home"), ".codex").path

    fun parseClaude(output: String): List<AgentModel> {
        val line = output.lineSequence().firstOrNull { it.contains("\"control_response\"") } ?: return emptyList()
        val models = JsonParser.parseString(line).asJsonObject
            .getAsJsonObject("response")?.getAsJsonObject("response")?.getAsJsonArray("models") ?: return emptyList()
        return models.map { it.asJsonObject }.filter { it.text("value") != "default" }.mapNotNull { m ->
            val id = m.text("resolvedModel").ifEmpty { m.text("value") }
            val label = m.text("description").substringBefore(" ·", "").ifEmpty { m.text("displayName") }
            if (id.isEmpty()) null else AgentModel(id, label.ifEmpty { id })
        }.distinctBy { it.id }
    }

    fun parseCodex(json: String): List<AgentModel> =
        JsonParser.parseString(json).asJsonObject.getAsJsonArray("models")?.toList().orEmpty()
            .map { it.asJsonObject }
            .filter { it.text("visibility") != "hide" && it.text("slug").isNotEmpty() }
            .map { AgentModel(it.text("slug"), it.text("display_name").ifEmpty { it.text("slug") }) }

    /** The CLI lists one entry per reasoning effort; Air identifies the model without it. */
    fun parseAntigravity(output: String): List<AgentModel> =
        output.lineSequence().map { it.trim().split('\t') }.filter { it.size == 2 }.map { (id, label) ->
            if (EFFORT_SUFFIX.containsMatchIn(id)) {
                AgentModel(id.replace(EFFORT_SUFFIX, ""), label.substringBeforeLast(" ("))
            } else {
                AgentModel(id, label)
            }
        }.distinctBy { it.id }.toList()

    fun parseCopilot(output: String): List<AgentModel> =
        output.lineSequence().dropWhile { !it.trim().startsWith("`model`:") }.drop(1)
            .takeWhile { it.trim().startsWith("- \"") }
            .map { it.trim().removePrefix("- \"").substringBefore('"') }
            .map { AgentModel(it, it) }.toList()

    private fun JsonObject.text(key: String): String =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()

    private fun run(command: List<String>, input: String? = null, lastLine: (String) -> Boolean = { false }): String {
        val windows = System.getProperty("os.name").startsWith("Windows")
        val process = ProcessBuilder(if (windows) listOf("cmd.exe", "/c") + command else command)
            .directory(File(System.getProperty("user.home")))
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        fun stop() {
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
        }
        val watchdog = thread(isDaemon = true, name = "AgentTracks model list timeout") {
            try {
                if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) stop()
            } catch (_: InterruptedException) {
                // The list arrived in time.
            }
        }
        try {
            // Claude Code answers only while its input stays open.
            if (input != null) {
                process.outputStream.write((input + "\n").toByteArray())
                process.outputStream.flush()
            } else {
                process.outputStream.close()
            }
            val text = StringBuilder()
            for (line in process.inputStream.bufferedReader().lineSequence()) {
                text.appendLine(line)
                if (lastLine(line)) break
            }
            return text.toString()
        } finally {
            stop()
            watchdog.interrupt()
        }
    }
}
