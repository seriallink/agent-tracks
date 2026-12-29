package dev.monaco.agenttracks

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.OffsetDateTime

class TrackParserTest {

    @TempDir
    lateinit var tmp: Path

    @Test
    fun `create and parse round-trip preserves metadata and goal`() {
        val file = TrackParser.createTrack(
            tracksDir = tmp,
            title = "Features",
            owner = "codex",
            goal = "Implement DataLoader batching",
            sessionUrl = "agent-thread-view://4/codex/4de76426/abc123",
        )
        assertEquals("features.md", file.fileName.toString())

        val parsed = TrackParser.parse(file)
        assertEquals("features", parsed.track)
        assertEquals("Features", parsed.title)
        assertEquals("codex", parsed.owner)
        assertEquals("active", parsed.status)
        assertEquals("codex", parsed.session.agent)
        assertEquals("Features", parsed.session.title)
        assertEquals("agent-thread-view://4/codex/4de76426/abc123", parsed.session.url)
        assertEquals("Implement DataLoader batching", parsed.goal)
        assertTrue(parsed.worktrees.isEmpty())
    }

    @Test
    fun `clearing what waits for the user keeps the rest`() {
        val file = TrackParser.createTrack(tmp, "Vulns", "claude", "Goal")
        Files.writeString(
            file,
            Files.readString(file).replace("status: active", "status: waiting-user\nwaiting: \"Merge PR 9?\"\nnow: \"x\""),
        )
        assertEquals("Merge PR 9?", TrackParser.parse(file).waiting)
        TrackParser.clearWaiting(file)
        val after = TrackParser.parse(file)
        assertEquals("", after.waiting)
        assertEquals("active", after.status)
        assertEquals("x", after.now)
        assertEquals("Goal", after.goal)
    }

    @Test
    fun `a blocked track says who, on what and for how long`() {
        val file = TrackParser.createTrack(tmp, "Sonia", "claude", "Goal")
        val block = "blocked: \"Front: publish X\"\nblocked_on: \"ui#7\"\nblocked_since: 2026-12-20T10:00:00-03:00\nwaiting: \"Decide Y\""
        Files.writeString(file, Files.readString(file).replace("status: active", "status: waiting-user\n$block"))
        val now = OffsetDateTime.parse("2026-12-26T12:00:00-03:00")
        assertEquals("Decide Y; Front: publish X (ui#7) · 6d", TrackParser.parse(file).reason(needsApproval = false, now))

        TrackParser.clearWaiting(file)
        assertEquals("blocked", TrackParser.parse(file).status)
        assertEquals("Approval in its tab; Front: publish X (ui#7) · 6d", TrackParser.parse(file).reason(needsApproval = true, now))

        TrackParser.clearBlocked(file)
        assertEquals("active", TrackParser.parse(file).status)
        assertEquals("", TrackParser.parse(file).reason(needsApproval = false, now))
    }

    @Test
    fun `a session replaces what tied the track to another one, and leaves with its agent`() {
        val file = TrackParser.createTrack(tmp, "Docs", "claude", "Goal", sessionUrl = "claude-code://old")
        TrackParser.linkSession(file, "claude", "s-1", url = "", airId = "")
        val linked = TrackParser.parse(file).session
        assertEquals(listOf("s-1", "", ""), listOf(linked.id, linked.url, linked.airId))
        assertEquals("Goal", TrackParser.parse(file).goal)

        TrackParser.updateOwner(file, "claude", sessionUrl = "claude-code://new")
        assertEquals("s-1", TrackParser.parse(file).session.id)
        TrackParser.updateOwner(file, "codex", sessionUrl = "")
        assertEquals("", TrackParser.parse(file).session.id)
    }

    @Test
    fun `updateSessionUrl preserves body and updated_at while setting url`() {
        val file = TrackParser.createTrack(tmp, "Tests", "copilot", "Own test infra")
        val before = TrackParser.parse(file)
        assertEquals("", before.session.url)

        val copilotUrl = "agent-thread-view://4//4de76426/7mv6qo1atucudkzzalfk8yxhj"
        TrackParser.updateSessionUrl(file, "copilot", copilotUrl, "local:abc-123")

        val after = TrackParser.parse(file)
        assertEquals(copilotUrl, after.session.url)
        assertEquals("local:abc-123", after.session.airId)
        assertEquals("", after.session.id)
        assertEquals("copilot", after.session.agent)
        assertEquals(before.updatedAt, after.updatedAt)
        assertEquals("Own test infra", after.goal)
    }

    @Test
    fun `updateOwner switches owner, status and clears stale air_id`() {
        val file = TrackParser.createTrack(tmp, "Fixes", "antigravity", "Fix bugs")
        TrackParser.updateSessionUrl(file, "antigravity", "agent-thread-view://4//4de76426/old", "local:antigravity-id")
        assertEquals("local:antigravity-id", TrackParser.parse(file).session.airId)

        TrackParser.updateOwner(file, "copilot", "")
        val switched = TrackParser.parse(file)
        assertEquals("copilot", switched.owner)
        assertEquals("active", switched.status)
        assertEquals("copilot", switched.session.agent)
        assertEquals("", switched.session.url)
        assertEquals("", switched.session.airId)

        TrackParser.updateOwner(file, "codex", "agent-thread-view://4/codex/4de76426/new", "local:codex-id")
        val withNewTab = TrackParser.parse(file)
        assertEquals("codex", withNewTab.owner)
        assertEquals("local:codex-id", withNewTab.session.airId)

        TrackParser.updateOwner(file, "none")
        val idle = TrackParser.parse(file)
        assertEquals("none", idle.owner)
        assertEquals("idle", idle.status)
    }

    @Test
    fun `renameTrack renames file and frontmatter fields`() {
        val file = TrackParser.createTrack(tmp, "Claude Code", "claude", "CVE follow-up")
        val renamed = TrackParser.renameTrack(file, "Vulns")

        assertFalse(Files.exists(file))
        assertTrue(Files.exists(renamed))
        assertEquals("vulns.md", renamed.fileName.toString())

        val parsed = TrackParser.parse(renamed)
        assertEquals("vulns", parsed.track)
        assertEquals("Vulns", parsed.title)
        assertEquals("Vulns", parsed.session.title)
        assertEquals("CVE follow-up", parsed.goal)
    }

    @Test
    fun `parse reads worktrees list cleanly`() {
        val md = """
            ---
            track: tests
            title: Tests
            owner: copilot
            status: active
            updated_at: 2026-12-20T18:28:36-03:00
            session:
              agent: copilot
              title: Tests
              id: ""
              url: "agent-thread-view://4//4de76426/7mv6qo1atucudkzzalfk8yxhj"
            worktrees:
              - path: C:/Dev/repo/.worktrees/a
                branch: test/a
                pr: 363
              - path: C:/Dev/repo/.worktrees/b
                branch: test/b
                pr: 407
            ---

            ## Goal

            Keep tests green.
        """.trimIndent()
        val file = tmp.resolve("tests.md")
        Files.writeString(file, md)

        val parsed = TrackParser.parse(file)
        assertEquals(2, parsed.worktrees.size)
        assertEquals("test/a", parsed.worktrees[0].branch)
        assertEquals("363", parsed.worktrees[0].pr)
        assertEquals("test/b", parsed.worktrees[1].branch)
        assertEquals("Keep tests green.", parsed.goal)
    }
}
