package dev.monaco.agenttracks

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TabMatchingTest {

    @Test
    fun `a claude session is titled before anything else is sent`() {
        assertEquals(
            listOf("/rename My track", "/model claude-x", "/track new my-track"),
            TabNavigator.firstMessages("My  track", "claude-x", "/track new my-track").map { it.first },
        )
        assertEquals(
            listOf("/rename Docs", "/track take docs"),
            TabNavigator.firstMessages("Docs", null, "/track take docs").map { it.first },
        )
    }

    @Test
    fun `detectAgentFromMeta identifies all four agents accurately`() {
        assertEquals(
            "claude",
            TabNavigator.detectAgentFromMeta(
                url = "claude-code://50a7bf1c-1126-4856-b161-af2c4de55d8e",
                className = "com.github.yhk1038.claudecodegui.editor.ClaudeCodeVirtualFile",
            ),
        )
        assertEquals(
            "codex",
            TabNavigator.detectAgentFromMeta(
                url = "agent-thread-view://4/codex/4de76426/6o2lys9xt72ypz3lqi2qjs2l7",
                className = "com.intellij.air.thread.view.AgentThreadViewVirtualFile",
            ),
        )
        assertEquals(
            "antigravity",
            TabNavigator.detectAgentFromMeta(
                url = "agent-thread-view://4/acp.dynamic.6163702e72656769737472792e616e7469677261766974792d616370/4de76426/dr2zjqvia7bbv0z2tewl9h0wy",
                className = "com.intellij.air.thread.view.AgentThreadViewVirtualFile",
            ),
        )
        assertEquals(
            "copilot",
            TabNavigator.detectAgentFromMeta(
                url = "agent-thread-view://4//4de76426/7mv6qo1atucudkzzalfk8yxhj",
                className = "com.intellij.air.thread.view.AgentThreadViewVirtualFile",
                directAgentId = "acp.registry.github-copilot",
            ),
        )
        // Fallback to "air" when Air URL has empty segment and no directAgentId
        assertEquals(
            "air",
            TabNavigator.detectAgentFromMeta(
                url = "agent-thread-view://4//4de76426/7mv6qo1atucudkzzalfk8yxhj",
                className = "com.intellij.air.thread.view.AgentThreadViewVirtualFile",
            ),
        )
        // Non-agent files return null
        assertNull(
            TabNavigator.detectAgentFromMeta(
                url = "file:///C:/Dev/repo/main.go",
                className = "com.intellij.openapi.vfs.newvfs.impl.VirtualFileImpl",
            ),
        )
    }

    @Test
    fun `normalizeAgentId decodes hex-encoded acp dynamic ids`() {
        assertEquals(
            "antigravity",
            TabNavigator.normalizeAgentId("acp.dynamic.6163702e72656769737472792e616e7469677261766974792d616370"),
        )
        assertEquals("copilot", TabNavigator.normalizeAgentId("acp.registry.github-copilot"))
        assertEquals("codex", TabNavigator.normalizeAgentId("codex"))
        assertEquals("claude", TabNavigator.normalizeAgentId("claude-code"))
    }

    @Test
    fun `matchesTrackTitle handles exact and handoff-prefixed titles`() {
        assertTrue(TabNavigator.matchesTrackTitle("Vulns", listOf("vulns")))
        assertTrue(TabNavigator.matchesTrackTitle("Handoff Take Vulns", listOf("vulns")))
        assertTrue(TabNavigator.matchesTrackTitle("/handoff take tests", listOf("tests")))
        assertTrue(TabNavigator.matchesTrackTitle("/handoff save features", listOf("features")))
        assertTrue(TabNavigator.matchesTrackTitle("/track take tests", listOf("tests")))
        assertTrue(TabNavigator.matchesTrackTitle("/track new ideas", listOf("ideas")))
        assertTrue(TabNavigator.matchesTrackTitle("/track reload ideas", listOf("ideas")))
        assertFalse(TabNavigator.matchesTrackTitle("Track take tests", listOf("tests")))
        assertTrue(TabNavigator.matchesTrackTitle("Take fixes handoff", listOf("fixes")))
        assertTrue(TabNavigator.matchesTrackTitle("Resume Docs handoff", listOf("docs")))
        assertTrue(TabNavigator.matchesTrackTitle("Milestones", listOf("milestones")))
        assertFalse(TabNavigator.matchesTrackTitle("Fixes", listOf("features")))
        assertFalse(TabNavigator.matchesTrackTitle("Agents", listOf("antigravity")))
    }

    @Test
    fun `selectBestCatalogCandidate picks newest non-archived session for matching owner`() {
        val candidates = listOf(
            TabNavigator.CatalogCandidate("Vulns", "antigravity", 100L, archived = true, rowId = "arch"),
            TabNavigator.CatalogCandidate("Handoff Take Vulns", "antigravity", 900L, archived = false, rowId = "handoff-newer"),
            TabNavigator.CatalogCandidate("Vulns", "antigravity", 300L, archived = false, rowId = "exact-clean"),
            TabNavigator.CatalogCandidate("Vulns", "copilot", 400L, archived = false, rowId = "other-agent"),
            TabNavigator.CatalogCandidate("/handoff take tests", "copilot", 800L, archived = false, rowId = "tests-handoff"),
            TabNavigator.CatalogCandidate("Tests", "copilot", 500L, archived = false, rowId = "tests-copilot"),
        )

        // Exact title ("Vulns") must beat newer handoff-prefixed duplicate ("Handoff Take Vulns").
        val pickedVulns = TabNavigator.selectBestCatalogCandidate(candidates, listOf("vulns"), "antigravity")
        assertEquals("exact-clean", pickedVulns?.rowId)

        // Exact title ("Tests") must beat newer "/handoff take tests".
        val pickedTests = TabNavigator.selectBestCatalogCandidate(candidates, listOf("tests"), "copilot")
        assertEquals("tests-copilot", pickedTests?.rowId)

        // Falls back to handoff-prefixed when no exact title exists.
        val onlyHandoff = listOf(
            TabNavigator.CatalogCandidate("Handoff Take Docs", "codex", 200L, archived = false, rowId = "docs-handoff"),
        )
        assertEquals("docs-handoff", TabNavigator.selectBestCatalogCandidate(onlyHandoff, listOf("docs"), "codex")?.rowId)

        val missingCodex = TabNavigator.selectBestCatalogCandidate(candidates, listOf("tests"), "codex")
        assertNull(missingCodex)
    }

    @Test
    fun `parseUpdateXml ignores xml declaration version 1_0 and reads plugin version`() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <plugins>
              <plugin id="dev.monaco.agent-tracks" url="file:/C:/Dev/plugins/agent-tracks/build/distributions/agent-tracks-0.12.1.zip" version="0.12.1">
                <idea-version since-build="243"/>
              </plugin>
            </plugins>
        """.trimIndent()
        val parsed = PluginSelfUpdater.parseUpdateXml(xml)
        assertEquals("0.12.1", parsed?.first)
        assertEquals("file:/C:/Dev/plugins/agent-tracks/build/distributions/agent-tracks-0.12.1.zip", parsed?.second)
    }
}
