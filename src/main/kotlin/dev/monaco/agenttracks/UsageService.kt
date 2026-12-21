package dev.monaco.agenttracks

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.text.NumberFormat
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

data class UsageBar(
    val label: String,
    val usedPercent: Int,
    val detail: String,
    val resetText: String = "",
)

data class AgentUsageReport(
    val agentId: String,
    val title: String,
    val plan: String = "",
    val browserUrl: String,
    val bars: List<UsageBar> = emptyList(),
    val source: String = "",
    val note: String = "",
)

object UsageService {
    const val CLAUDE_URL = "https://claude.ai/settings/usage"
    const val CODEX_URL = "https://chatgpt.com/settings/usage?tab=overview"
    const val ANTIGRAVITY_URL = "https://antigravity.google.com/remote?settingsOpen=true&settingsScreen=Models"
    const val COPILOT_URL = "https://github.com/settings/billing/premium_requests_usage"

    private val DATE_FMT = DateTimeFormatter.ofPattern("MMM d, HH:mm", Locale.US)
        .withZone(ZoneId.systemDefault())
    private val DATE_SHORT_FMT = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)
        .withZone(ZoneId.systemDefault())

    fun fetchAll(): List<AgentUsageReport> {
        val fClaude = CompletableFuture.supplyAsync { fetchClaudeUsage() }
        val fCodex = CompletableFuture.supplyAsync { fetchCodexUsage() }
        val fAgy = CompletableFuture.supplyAsync { fetchAntigravityUsage() }
        val fCopilot = CompletableFuture.supplyAsync { fetchCopilotUsage() }
        return listOf(fClaude, fCodex, fAgy, fCopilot).map { f ->
            runCatching { f.get(15, TimeUnit.SECONDS) }.getOrElse {
                AgentUsageReport("unknown", "Agent", browserUrl = "", note = "Timed out loading usage.")
            }
        }
    }

    fun fetchClaudeUsage(now: Instant = Instant.now()): AgentUsageReport {
        val home = Path.of(System.getProperty("user.home"))
        val claudeDir = System.getenv("CLAUDE_CONFIG_DIR")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
            ?: home.resolve(".claude")

        val bars = mutableListOf<UsageBar>()
        var note = "Claude web limits are not exposed by the CLI. Click 'Open in Browser' to view live usage."

        // Check recent local session transcript for a rate-limit 429 message (within last 24h)
        runCatching {
            val projectsDir = claudeDir.resolve("projects")
            if (Files.isDirectory(projectsDir)) {
                val latest = findLatestFile(projectsDir, ".jsonl")
                if (latest != null) {
                    val mtime = Files.getLastModifiedTime(latest).toInstant()
                    if (Duration.between(mtime, now).toHours() <= 24) {
                        val tail = readTailUtf8(latest, 256 * 1024)
                        val limitHit = parseClaudeRateLimitNotice(tail)
                        if (limitHit != null) {
                            bars.add(
                                UsageBar(
                                    label = limitHit.first,
                                    usedPercent = 100,
                                    detail = "100% used (rate limit hit)",
                                    resetText = limitHit.second,
                                )
                            )
                            note = "Detected recent rate-limit notice in local Claude session log."
                        }
                    }
                }
            }
        }

        return AgentUsageReport(
            agentId = "claude",
            title = "Claude",
            browserUrl = CLAUDE_URL,
            bars = bars,
            source = "claude.ai/settings/usage",
            note = note,
        )
    }

    fun fetchCodexUsage(now: Instant = Instant.now()): AgentUsageReport {
        val home = Path.of(System.getProperty("user.home"))
        val codexDir = System.getenv("CODEX_HOME")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
            ?: home.resolve(".codex")
        val sessionsDir = codexDir.resolve("sessions")

        if (!Files.isDirectory(sessionsDir)) {
            return AgentUsageReport(
                agentId = "codex",
                title = "Codex",
                browserUrl = CODEX_URL,
                source = "~/.codex/sessions",
                note = "No local Codex sessions found yet.",
            )
        }

        val latest = findLatestFile(sessionsDir, ".jsonl", prefix = "rollout-")
            ?: return AgentUsageReport(
                agentId = "codex",
                title = "Codex",
                browserUrl = CODEX_URL,
                source = "~/.codex/sessions",
                note = "No Codex rollout files found yet.",
            )

        val tail = runCatching { readTailUtf8(latest, 1024 * 1024) }.getOrDefault("")
        val rateLine = tail.lineSequence()
            .filter { it.contains("\"rate_limits\"") && it.contains("\"used_percent\"") }
            .lastOrNull()

        if (rateLine == null) {
            return AgentUsageReport(
                agentId = "codex",
                title = "Codex",
                browserUrl = CODEX_URL,
                source = "~/.codex/sessions",
                note = "No rate-limit data recorded in latest Codex session.",
            )
        }

        val (plan, bars) = parseCodexRateLimits(rateLine, now)
        val mtime = runCatching { Files.getLastModifiedTime(latest).toInstant() }.getOrNull()
        val ageNote = mtime?.let { "Last Codex event: ${DATE_FMT.format(it)}" } ?: ""

        return AgentUsageReport(
            agentId = "codex",
            title = "Codex",
            plan = plan,
            browserUrl = CODEX_URL,
            bars = bars,
            source = "~/.codex/sessions",
            note = ageNote,
        )
    }

    fun fetchAntigravityUsage(now: Instant = Instant.now()): AgentUsageReport {
        val output = runCommand(listOf("agy", "usage"), timeoutSeconds = 10)
            ?: return AgentUsageReport(
                agentId = "antigravity",
                title = "Antigravity",
                browserUrl = ANTIGRAVITY_URL,
                source = "agy usage",
                note = "Could not run 'agy usage' (CLI not found or timed out).",
            )

        val bars = parseAgyUsage(output, now)
        return AgentUsageReport(
            agentId = "antigravity",
            title = "Antigravity",
            browserUrl = ANTIGRAVITY_URL,
            bars = bars,
            source = "agy usage",
            note = if (bars.isEmpty()) "No quota lines returned by 'agy usage'." else "",
        )
    }

    fun fetchCopilotUsage(now: Instant = Instant.now()): AgentUsageReport {
        val output = runCommand(listOf("gh", "api", "/copilot_internal/user"), timeoutSeconds = 10)
            ?: return AgentUsageReport(
                agentId = "copilot",
                title = "GitHub Copilot",
                browserUrl = COPILOT_URL,
                source = "gh api",
                note = "Run 'gh auth login' to fetch Copilot quota automatically.",
            )

        val (plan, bars) = parseCopilotUsage(output, now)
        return AgentUsageReport(
            agentId = "copilot",
            title = "GitHub Copilot",
            plan = plan,
            browserUrl = COPILOT_URL,
            bars = bars,
            source = "gh api /copilot_internal/user",
            note = if (bars.isEmpty()) "Could not parse Copilot quota snapshot." else "",
        )
    }

    internal fun parseAgyUsage(output: String, now: Instant = Instant.now()): List<UsageBar> {
        val bars = mutableListOf<UsageBar>()
        for (rawLine in output.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.equals("Quota:", ignoreCase = true)) continue
            val cols = if (line.contains("\t")) {
                line.split("\t").map { it.trim() }
            } else {
                line.split(Regex("\\s{2,}")).map { it.trim() }
            }
            if (cols.size < 3) continue
            val group = cols[0]
            val windowRaw = cols[1]
            val pctMatch = Regex("(\\d+(?:\\.\\d+)?)%").find(cols[2]) ?: continue
            val remaining = pctMatch.groupValues[1].toDouble().roundToInt().coerceIn(0, 100)
            val used = (100 - remaining).coerceIn(0, 100)

            val shortWindow = when {
                windowRaw.contains("Five Hour", ignoreCase = true) -> "5h limit"
                windowRaw.contains("Weekly", ignoreCase = true) -> "Weekly limit"
                else -> windowRaw.replace("Remaining", "", ignoreCase = true).trim()
            }
            val resetRaw = cols.getOrNull(3).orEmpty()
            val resetText = parseInstantFlexible(resetRaw)?.let { formatResetCountdown(it, now) }
                ?: if (resetRaw.isNotBlank()) "Resets $resetRaw" else ""

            bars.add(
                UsageBar(
                    label = "$group · $shortWindow",
                    usedPercent = used,
                    detail = "$remaining% left",
                    resetText = resetText,
                )
            )
        }
        return bars
    }

    internal fun parseCodexRateLimits(jsonlLine: String, now: Instant = Instant.now()): Pair<String, List<UsageBar>> {
        val rlStart = jsonlLine.indexOf("\"rate_limits\"")
        if (rlStart < 0) return "" to emptyList()
        val slice = jsonlLine.substring(rlStart)

        val planRaw = Regex("\"plan_type\"\\s*:\\s*\"([^\"]+)\"").find(slice)?.groupValues?.get(1).orEmpty()
        val plan = planRaw.replaceFirstChar { it.uppercase() }

        val bars = mutableListOf<UsageBar>()
        extractObjectBlock(slice, "primary")?.let { block ->
            parseCodexWindow(block, "5-hour limit", now)?.let { bars.add(it) }
        }
        extractObjectBlock(slice, "secondary")?.let { block ->
            parseCodexWindow(block, "Weekly limit", now)?.let { bars.add(it) }
        }
        return plan to bars
    }

    private fun parseCodexWindow(block: String, fallbackLabel: String, now: Instant): UsageBar? {
        val used = Regex("\"used_percent\"\\s*:\\s*(\\d+(?:\\.\\d+)?)")
            .find(block)?.groupValues?.get(1)?.toDoubleOrNull() ?: return null
        val windowMin = Regex("\"window_minutes\"\\s*:\\s*(\\d+)")
            .find(block)?.groupValues?.get(1)?.toIntOrNull()
        val resetsAt = Regex("\"resets_at\"\\s*:\\s*(\\d+)")
            .find(block)?.groupValues?.get(1)?.toLongOrNull()

        val label = when (windowMin) {
            300 -> "5-hour limit"
            10080 -> "Weekly limit"
            else -> fallbackLabel
        }
        val usedInt = used.roundToInt().coerceIn(0, 100)
        val leftInt = (100 - usedInt).coerceIn(0, 100)
        val resetText = resetsAt?.let { formatResetCountdown(Instant.ofEpochSecond(it), now) }.orEmpty()

        return UsageBar(
            label = label,
            usedPercent = usedInt,
            detail = "$leftInt% left",
            resetText = resetText,
        )
    }

    internal fun parseCopilotUsage(json: String, now: Instant = Instant.now()): Pair<String, List<UsageBar>> {
        val planRaw = Regex("\"copilot_plan\"\\s*:\\s*\"([^\"]+)\"").find(json)?.groupValues?.get(1).orEmpty()
        val skuRaw = Regex("\"access_type_sku\"\\s*:\\s*\"([^\"]+)\"").find(json)?.groupValues?.get(1).orEmpty()
        val plan = when {
            skuRaw.contains("plus", ignoreCase = true) -> "Pro+"
            planRaw.contains("pro", ignoreCase = true) -> "Pro"
            planRaw.contains("enterprise", ignoreCase = true) -> "Enterprise"
            planRaw.contains("business", ignoreCase = true) -> "Business"
            planRaw.contains("free", ignoreCase = true) -> "Free"
            else -> planRaw.replace("_", " ").replaceFirstChar { it.uppercase() }
        }

        val resetIso = Regex("\"quota_reset_date_utc\"\\s*:\\s*\"([^\"]+)\"").find(json)?.groupValues?.get(1)
            ?: Regex("\"quota_reset_date\"\\s*:\\s*\"([^\"]+)\"").find(json)?.groupValues?.get(1)
        val resetText = resetIso?.let { iso ->
            parseInstantFlexible(iso)?.let { inst ->
                "${formatResetCountdown(inst, now)} (${DATE_SHORT_FMT.format(inst)})"
            } ?: "Resets $iso"
        }.orEmpty()

        val premBlock = extractObjectBlock(json, "premium_interactions") ?: return plan to emptyList()
        val pctRemaining = Regex("\"percent_remaining\"\\s*:\\s*(\\d+(?:\\.\\d+)?)")
            .find(premBlock)?.groupValues?.get(1)?.toDoubleOrNull()
        val creditsUsed = Regex("\"credits_used\"\\s*:\\s*(\\d+(?:\\.\\d+)?)")
            .find(premBlock)?.groupValues?.get(1)?.toDoubleOrNull()?.roundToInt()
        val entitlement = Regex("\"entitlement\"\\s*:\\s*(\\d+(?:\\.\\d+)?)")
            .find(premBlock)?.groupValues?.get(1)?.toDoubleOrNull()?.roundToInt()

        val usedPct = when {
            pctRemaining != null -> (100.0 - pctRemaining).roundToInt().coerceIn(0, 100)
            creditsUsed != null && entitlement != null && entitlement > 0 ->
                ((creditsUsed * 100.0) / entitlement).roundToInt().coerceIn(0, 100)
            else -> return plan to emptyList()
        }

        val nf = NumberFormat.getIntegerInstance(Locale.US)
        val detail = if (creditsUsed != null && entitlement != null && entitlement > 0) {
            val leftPctStr = pctRemaining?.let { String.format(Locale.US, "%.1f%%", it) }
                ?: "${100 - usedPct}%"
            "${nf.format(creditsUsed)} / ${nf.format(entitlement)} credits ($leftPctStr left)"
        } else {
            "${100 - usedPct}% left"
        }

        return plan to listOf(
            UsageBar(
                label = "Included AI credits",
                usedPercent = usedPct,
                detail = detail,
                resetText = resetText,
            )
        )
    }

    internal fun parseClaudeRateLimitNotice(text: String): Pair<String, String>? {
        val re = Regex("You've hit your (weekly|5-hour|session) limit[^\"\\n]*?resets ([^\"\\n)]+)", RegexOption.IGNORE_CASE)
        val match = re.findAll(text).lastOrNull() ?: return null
        val kind = match.groupValues[1].replaceFirstChar { it.uppercase() } + " limit"
        val reset = "Resets ${match.groupValues[2].trim()}"
        return kind to reset
    }

    internal fun formatResetCountdown(resetInstant: Instant, now: Instant = Instant.now()): String {
        val diff = Duration.between(now, resetInstant)
        if (diff.isNegative || diff.isZero) return "Resetting soon"
        val totalMinutes = diff.toMinutes()
        val days = totalMinutes / (24 * 60)
        val hours = (totalMinutes % (24 * 60)) / 60
        val mins = totalMinutes % 60
        return when {
            days > 0 -> "Resets in ${days}d ${hours}h"
            hours > 0 -> "Resets in ${hours}h ${mins}m"
            else -> "Resets in ${mins}m"
        }
    }

    private fun parseInstantFlexible(raw: String): Instant? {
        if (raw.isBlank()) return null
        return runCatching { Instant.parse(raw) }.getOrNull()
            ?: runCatching {
                if (raw.matches(Regex("\\d{4}-\\d{2}-\\d{2}"))) Instant.parse("${raw}T00:00:00Z") else null
            }.getOrNull()
    }

    private fun extractObjectBlock(json: String, key: String): String? {
        val keyIdx = json.indexOf("\"$key\"")
        if (keyIdx < 0) return null
        val braceStart = json.indexOf('{', keyIdx)
        if (braceStart < 0) return null
        var depth = 0
        for (i in braceStart until json.length) {
            when (json[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return json.substring(braceStart, i + 1)
                }
            }
        }
        return null
    }

    private fun findLatestFile(root: Path, suffix: String, prefix: String = ""): Path? {
        var latest: Path? = null
        var latestMs = -1L
        runCatching {
            Files.walk(root).use { stream ->
                stream.filter { Files.isRegularFile(it) }.forEach { p ->
                    val name = p.fileName.toString()
                    if (name.endsWith(suffix) && (prefix.isEmpty() || name.startsWith(prefix))) {
                        val ms = runCatching { Files.getLastModifiedTime(p).toMillis() }.getOrDefault(-1L)
                        if (ms > latestMs) {
                            latestMs = ms
                            latest = p
                        }
                    }
                }
            }
        }
        return latest
    }

    private fun readTailUtf8(file: Path, maxBytes: Int): String {
        val size = Files.size(file)
        val start = (size - maxBytes).coerceAtLeast(0L)
        val len = (size - start).toInt()
        val buf = ByteArray(len)
        Files.newByteChannel(file).use { ch ->
            ch.position(start)
            val bb = java.nio.ByteBuffer.wrap(buf)
            while (bb.hasRemaining()) {
                if (ch.read(bb) <= 0) break
            }
        }
        return String(buf, Charsets.UTF_8)
    }

    private fun runCommand(command: List<String>, timeoutSeconds: Long): String? {
        val isWin = System.getProperty("os.name").lowercase().contains("win")
        val actualCmd = if (isWin) listOf("cmd.exe", "/c") + command else command
        return runCatching {
            val pb = ProcessBuilder(actualCmd)
            pb.redirectErrorStream(true)
            pb.directory(File(System.getProperty("user.home")))
            val proc = pb.start()
            val finished = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return null
            }
            if (proc.exitValue() != 0) return null
            proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrNull()
    }
}
