package dev.monaco.agenttracks

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.Instant

class SessionContextExtractorTest {

    @Test
    fun `parseClaudeTurns extracts clean user and assistant messages skipping tool results`() {
        val jsonl = """
            {"type":"user","timestamp":"2026-12-20T12:00:00Z","message":{"role":"user","content":"Check PR #83"}}
            {"type":"assistant","timestamp":"2026-12-20T12:00:05Z","message":{"role":"assistant","content":[{"type":"text","text":"Checking PR #83 now."}]}}
            {"type":"user","timestamp":"2026-12-20T12:00:06Z","message":{"role":"user","content":[{"type":"tool_result","content":"diff output"}]}}
            {"type":"assistant","timestamp":"2026-12-20T12:00:10Z","message":{"role":"assistant","content":[{"type":"text","text":"PR #83 looks clean except one nil check."}]}}
        """.trimIndent()

        val turns = SessionContextExtractor.parseClaudeTurns(jsonl)
        assertEquals(2, turns.size)
        assertEquals("user", turns[0].role)
        assertEquals("Check PR #83", turns[0].text)
        assertEquals("assistant", turns[1].role)
        assertEquals("PR #83 looks clean except one nil check.", turns[1].text)
    }

    @Test
    fun `parseCodexTurns extracts user messages and assistant replies`() {
        val jsonl = """
            {"timestamp":"2026-12-20T13:00:00Z","type":"event_msg","payload":{"type":"item_completed","item":{"type":"UserMessage","content":[{"type":"input_text","text":"Fix null default"}]}}}
            {"timestamp":"2026-12-20T13:01:00Z","type":"response_item","payload":{"type":"message","role":"assistant","content":[{"type":"output_text","text":"Opened PR #452 with tests."}]}}
        """.trimIndent()

        val turns = SessionContextExtractor.parseCodexTurns(jsonl)
        assertEquals(2, turns.size)
        assertEquals("user", turns[0].role)
        assertEquals("Fix null default", turns[0].text)
        assertEquals("assistant", turns[1].role)
        assertEquals("Opened PR #452 with tests.", turns[1].text)
    }

    @Test
    fun `parseCopilotTurns extracts user messages, assistant replies, and task_complete summary`() {
        val jsonl = """
            {"type":"user.message","timestamp":"2026-12-21T03:08:00Z","data":{"content":"Review gql PR #83"}}
            {"type":"assistant.message","timestamp":"2026-12-21T03:09:00Z","data":{"content":"Review complete: worktree clean."}}
            {"type":"assistant.message","timestamp":"2026-12-21T03:09:05Z","data":{"content":"","toolRequests":[{"name":"task_complete","arguments":{"summary":"Final summary of PR #83"}}]}}
        """.trimIndent()

        val turns = SessionContextExtractor.parseCopilotTurns(jsonl)
        assertEquals(2, turns.size)
        assertEquals("user", turns[0].role)
        assertEquals("Review gql PR #83", turns[0].text)
        assertEquals("assistant", turns[1].role)
        assertEquals("Final summary of PR #83", turns[1].text)
    }

    @Test
    fun `parseAntigravityTurns unwraps USER_REQUEST and ignores thinking`() {
        val jsonl = """
            {"type":"USER_INPUT","created_at":"2026-12-20T16:02:07Z","content":"<USER_REQUEST>\nAdd Usage tab\n</USER_REQUEST>"}
            {"type":"PLANNER_RESPONSE","created_at":"2026-12-20T16:02:20Z","thinking":"secret thought","content":"Added Usage tab in v0.13.0."}
        """.trimIndent()

        val turns = SessionContextExtractor.parseAntigravityTurns(jsonl)
        assertEquals(2, turns.size)
        assertEquals("user", turns[0].role)
        assertEquals("Add Usage tab", turns[0].text)
        assertEquals("assistant", turns[1].role)
        assertEquals("Added Usage tab in v0.13.0.", turns[1].text)
    }

    @Test
    fun `renderContextMarkdown includes metadata and turns`() {
        val track = AgentTrack(
            track = "gql",
            title = "gql",
            owner = "copilot",
            status = "active",
            updatedAt = "2026-12-21T07:00:00-03:00",
            session = TrackSession(),
            worktrees = emptyList(),
            goal = "GraphQL board",
            file = Path.of("gql.md"),
        )
        val ctx = ExtractedSessionContext(
            agent = "copilot",
            sourceFile = "/tmp/events.jsonl",
            title = "gql",
            turns = listOf(
                ExtractedTurn("user", "Check issue #2577", "2026-12-21T07:00:00Z"),
                ExtractedTurn("assistant", "Enum bug confirmed.", "2026-12-21T07:01:00Z"),
            ),
        )
        val md = SessionContextExtractor.renderContextMarkdown(track, ctx, "claude", Instant.parse("2026-12-21T10:00:00Z"))
        assertTrue(md.contains("# Handoff Context: gql"))
        assertTrue(md.contains("Copilot -> Claude"))
        assertTrue(md.contains("Check issue #2577"))
        assertTrue(md.contains("Enum bug confirmed."))
    }
}
