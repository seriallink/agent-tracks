package dev.monaco.agenttracks

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class SkillCatalogTest {

    @TempDir
    lateinit var tmp: Path

    private fun skill(base: String, folder: String, name: String, text: String): Path {
        val file = Files.createDirectories(tmp.resolve("$base/$folder/$name")).resolve("SKILL.md")
        Files.writeString(file, text)
        return file
    }

    @Test
    fun `the header gives the name, the description on one line and the argument hint`() {
        val text = "---\nname: go-tests\ndescription: >-\n  Where tests go:\n  only under tests.\n\n  Load before testing.\n" +
            "argument-hint: \"[package]\"\nallowed-tools:\n  - Read\n---\n# Body\nname: not this\n"
        val file = skill("p", ".claude/skills", "go-tests", text)
        assertEquals(
            AgentSkill("go-tests", "Where tests go: only under tests. Load before testing.", "[package]", file, SkillScope.PROJECT),
            SkillCatalog.read(file, SkillScope.PROJECT),
        )
        val bare = skill("p", ".claude/skills", "plain", "# No header\n")
        assertEquals(listOf("plain", ""), SkillCatalog.read(bare, SkillScope.PROJECT).let { listOf(it.name, it.description) })
    }

    @Test
    fun `a skill held by several folders is listed once, from the nearest scope`() {
        val mine = skill("project", ".claude/skills", "review", "---\nname: review\ndescription: project copy\n---\n")
        skill("project", ".agents/skills", "review", "---\nname: review\ndescription: bridge\n---\n")
        skill("home", ".claude/skills", "review", "---\nname: review\ndescription: personal copy\n---\n")
        skill("home", ".claude/skills", "aws", "---\nname: aws\ndescription: personal\n---\n")
        skill("workspace", ".agents/skills", "track", "---\nname: track\ndescription: shared\n---\n")
        Files.createDirectories(tmp.resolve("project/.claude/skills/empty"))

        val skills = SkillCatalog.list(tmp.resolve("project"), tmp.resolve("workspace"), tmp.resolve("home"))
        assertEquals(listOf("aws" to "Personal", "review" to "Project", "track" to "Workspace"), skills.map { it.name to it.scope.label })
        assertEquals(mine, skills.first { it.name == "review" }.file)
        // A project that is its own workspace is read once.
        assertEquals(listOf("review"), SkillCatalog.list(tmp.resolve("project"), tmp.resolve("project"), tmp.resolve("none")).map { it.name })
    }

    @Test
    fun `the outline keeps the headings outside the header and code blocks`() {
        val text = "---\nname: x\n# not a heading\n---\n# Title\n\n## Use\n```sh\n# a comment\n```\n### Detail\n#### Too deep\n#NoSpace\n"
        assertEquals(listOf("Title", "  Use", "    Detail"), SkillCatalog.outline(text))
    }

    /** Lists the real skills of a project; set AGENT_TRACKS_PROJECT to its folder. */
    @Test
    @EnabledIfEnvironmentVariable(named = "AGENT_TRACKS_PROJECT", matches = ".+")
    fun `the skills of a real project are listed`() {
        val project = Path.of(System.getenv("AGENT_TRACKS_PROJECT"))
        val skills = SkillCatalog.list(project, project.parent, Path.of(System.getProperty("user.home")))
        for ((scope, group) in skills.groupBy { it.scope }) println("$scope: ${group.size}")
        println("without a description: ${skills.filter { it.description.isBlank() }.map { it.name }}")
        skills.take(6).forEach { println("${it.name} [${it.argumentHint}] ${it.description.take(90)}") }
        assertTrue(skills.isNotEmpty())
    }
}
