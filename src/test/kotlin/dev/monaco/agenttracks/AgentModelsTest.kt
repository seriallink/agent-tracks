package dev.monaco.agenttracks

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

class AgentModelsTest {

    @Test
    fun `claude models come from the initialize response without the default row`() {
        val output = """{"type":"system","subtype":"hook"}""" + "\n" +
            """{"type":"control_response","response":{"response":{"models":[""" +
            """{"value":"default","resolvedModel":"claude-a-2","description":"A 2 · Best"},""" +
            """{"value":"a","resolvedModel":"claude-a-2","displayName":"A","description":"A 2 · Best"},""" +
            """{"value":"b","displayName":"B"}]}}}"""
        assertEquals(
            listOf(AgentModel("claude-a-2", "A 2"), AgentModel("b", "B")),
            AgentModels.parseClaude(output),
        )
        assertTrue(AgentModels.parseClaude("not json").isEmpty())
    }

    @Test
    fun `codex hides the models its catalog hides`() {
        val json = """{"models":[{"slug":"x-1","display_name":"X 1","visibility":"list"},{"slug":"y","visibility":"hide"}]}"""
        assertEquals(listOf(AgentModel("x-1", "X 1")), AgentModels.parseCodex(json))
    }

    @Test
    fun `antigravity efforts collapse into one model`() {
        val output = "Fetching available models...\nm-4-high\tM 4 (High)\nm-4-low\tM 4 (Low)\norch\tOrchestrator (Neon)\n"
        assertEquals(
            listOf(AgentModel("m-4", "M 4"), AgentModel("orch", "Orchestrator (Neon)")),
            AgentModels.parseAntigravity(output),
        )
    }

    @Test
    fun `copilot models stop at the next setting`() {
        val output = "  `model`: AI model to use.\n    - \"a-1\"\n    - \"b-2\"\n\n  `other`: values\n    - \"nope\"\n"
        assertEquals(listOf(AgentModel("a-1", "a-1"), AgentModel("b-2", "b-2")), AgentModels.parseCopilot(output))
    }

    @Test
    fun `an invalid default in the claude settings is overridden`() {
        assertEquals("default", AgentModels.claudeDefaultOverride("""{"model":"default"}"""))
        assertEquals(null, AgentModels.claudeDefaultOverride("""{"model":"claude-a-2"}"""))
        assertEquals(null, AgentModels.claudeDefaultOverride("{}"))
        assertEquals(null, AgentModels.claudeDefaultOverride(""))
    }

    /** Runs the installed CLIs; set AGENT_TRACKS_LIVE=1 to check them after an update. */
    @Test
    @EnabledIfEnvironmentVariable(named = "AGENT_TRACKS_LIVE", matches = "1")
    fun `installed agents list their models`() {
        val counts = listOf("claude", "codex", "antigravity", "copilot").associateWith { agent ->
            val start = System.nanoTime()
            val models = AgentModels.load(agent)
            println("$agent (${(System.nanoTime() - start) / 1_000_000} ms): ${models.joinToString { "${it.label} [${it.id}]" }}")
            models.size
        }
        assertTrue(counts.values.all { it > 0 }, counts.toString())
    }
}
