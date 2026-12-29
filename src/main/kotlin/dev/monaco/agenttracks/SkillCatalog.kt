package dev.monaco.agenttracks

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.isDirectory
import kotlin.io.path.name

/** A skill an agent can load: a folder with a `SKILL.md`. [argumentHint] is empty when it declares none. */
internal data class AgentSkill(
    val name: String,
    val description: String,
    val argumentHint: String,
    val file: Path,
    val scope: SkillScope,
)

internal enum class SkillScope(val label: String) { PROJECT("Project"), WORKSPACE("Workspace"), PERSONAL("Personal") }

/** Lists the skills of a project, of the workspace that holds it and of the user. */
internal object SkillCatalog {
    /** Where agents look for skills, in the order that decides which copy of a skill is shown. */
    private val FOLDERS = listOf(".claude/skills", ".agents/skills", ".codex/skills")
    private val BLOCK_SCALAR = Regex("^[>|][+-]?$")
    private const val OUTLINE_LIMIT = 40

    private class Cached(val stamp: String, val skill: AgentSkill)

    private val cache = ConcurrentHashMap<Path, Cached>()

    /**
     * Reads files, so call it in the background. A skill that several folders hold, such as the bridge another
     * agent reads, is listed once, from the nearest scope. Sorted by name.
     */
    fun list(project: Path?, workspace: Path?, userHome: Path): List<AgentSkill> {
        val bases = listOf(SkillScope.PROJECT to project, SkillScope.WORKSPACE to workspace, SkillScope.PERSONAL to userHome)
        val found = linkedMapOf<String, AgentSkill>()
        val seen = mutableSetOf<Path>()
        for ((scope, base) in bases) {
            if (base == null || !seen.add(base.toAbsolutePath().normalize())) continue
            for (folder in FOLDERS.map(base::resolve).filter { it.isDirectory() }) {
                Files.list(folder).use { dirs -> dirs.filter { it.isDirectory() }.toList() }
                    .map { it.resolve("SKILL.md") }.filter(Files::isRegularFile)
                    .mapNotNull { file -> cached(file, scope) }
                    .forEach { found.putIfAbsent(it.name.lowercase(), it) }
            }
        }
        return found.values.sortedBy { it.name.lowercase() }
    }

    private fun cached(file: Path, scope: SkillScope): AgentSkill? {
        val stamp = runCatching { "${Files.getLastModifiedTime(file)}:$scope" }.getOrNull() ?: return null
        cache[file]?.takeIf { it.stamp == stamp }?.let { return it.skill }
        return runCatching { read(file, scope) }.getOrNull()?.also { cache[file] = Cached(stamp, it) }
    }

    fun read(file: Path, scope: SkillScope): AgentSkill {
        val fields = frontmatter(Files.readString(file))
        return AgentSkill(
            name = fields["name"].orEmpty().ifEmpty { file.parent.name },
            description = fields["description"].orEmpty(),
            argumentHint = fields["argument-hint"].orEmpty(),
            file = file,
            scope = scope,
        )
    }

    /** The top-level keys of the YAML header, with block and multi-line values on one line. */
    fun frontmatter(text: String): Map<String, String> {
        val lines = text.replace("\r\n", "\n").lines()
        if (lines.firstOrNull()?.trim() != "---") return emptyMap()
        val fields = linkedMapOf<String, String>()
        var key: String? = null
        for (line in lines.drop(1).takeWhile { it.trim() != "---" }) {
            val top = Regex("^([A-Za-z][\\w-]*):(.*)$").matchEntire(line)
            if (top != null) {
                key = top.groupValues[1]
                val value = top.groupValues[2].trim()
                fields[key] = if (BLOCK_SCALAR.matches(value)) "" else unquote(value)
            } else if (key != null && line.startsWith(" ") && line.isNotBlank()) {
                fields[key] = listOf(fields[key].orEmpty(), line.trim()).filter { it.isNotEmpty() }.joinToString(" ")
            }
        }
        return fields
    }

    private fun unquote(value: String): String =
        if (value.length >= 2 && value.first() == value.last() && value.first() in "\"'") value.substring(1, value.length - 1) else value

    /** The headings of a skill down to the third level, indented by level, without those inside code blocks. */
    fun outline(text: String): List<String> {
        val headings = mutableListOf<String>()
        var inCode = false
        var inHeader = text.startsWith("---")
        for ((i, line) in text.replace("\r\n", "\n").lines().withIndex()) {
            if (inHeader) {
                if (i > 0 && line.trim() == "---") inHeader = false
                continue
            }
            if (line.trimStart().startsWith("```")) inCode = !inCode
            val heading = Regex("^(#{1,3}) +(.+)$").matchEntire(line) ?: continue
            if (!inCode) headings += "  ".repeat(heading.groupValues[1].length - 1) + heading.groupValues[2].trim()
        }
        return headings.take(OUTLINE_LIMIT)
    }
}
