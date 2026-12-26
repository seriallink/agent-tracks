package dev.monaco.agenttracks

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class TrackConflictsTest {

    @TempDir
    lateinit var tmp: Path

    private fun track(slug: String, header: String): AgentTrack {
        val file = tmp.resolve("$slug.md")
        Files.writeString(file, "---\ntrack: $slug\ntitle: ${slug.replaceFirstChar { it.uppercase() }}\n$header\n---\n")
        return TrackParser.parse(file)
    }

    @Test
    fun `parse reads now and claims`() {
        val t = track("features", "now: \"Int64 scalar\"\nclaims: \"graphql#38, GHSA-aaaa-bbbb-cccc\"")
        assertEquals("Int64 scalar", t.now)
        assertEquals(listOf("graphql#38", "GHSA-aaaa-bbbb-cccc"), t.claims)
    }

    @Test
    fun `a claim held twice is reported on both tracks`() {
        val tracks = listOf(
            track("features", "claims: \"graphql#38, graphql#40\""),
            track("fixes", "claims: \"graphql#38\""),
            track("docs", "claims: \"handler#38\""),
        )
        assertEquals(
            mapOf("features" to listOf("Fixes: graphql#38"), "fixes" to listOf("Features: graphql#38")),
            TrackConflicts.find(tracks, emptyMap()),
        )
    }

    @Test
    fun `worktrees that change the same file of one repository conflict`() {
        val tracks = listOf(
            track("features", "worktrees:\n  - path: /w/a\n    branch: a"),
            track("fixes", "worktrees:\n  - path: /w/b\n    branch: b"),
        )
        val overlap = mapOf("/w/a" to setOf("r:x/plan.go", "r:schema.go"), "/w/b" to setOf("r:x/plan.go"))
        assertEquals(listOf("Fixes: plan.go"), TrackConflicts.find(tracks, overlap)["features"])

        val otherRepo = mapOf("/w/a" to setOf("r:plan.go"), "/w/b" to setOf("s:plan.go"))
        assertTrue(TrackConflicts.find(tracks, otherRepo).isEmpty())
    }

    @Test
    fun `new tracks have a scope to agree and an inbox`() {
        val body = Files.readString(TrackParser.createTrack(tmp, "Ideas", "claude", ""))
        assertTrue(body.contains("## Scope\n\nNot agreed yet."))
        assertTrue(body.contains("## Inbox\n"))
    }
}
