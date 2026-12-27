package dev.monaco.agenttracks

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path

class TrackStatusTest {

    private fun track(waiting: String = "", blocked: String = "", status: String = "active", archived: Boolean = false) =
        AgentTrack("x", "X", "claude", status, "", TrackSession(), emptyList(), "", Path.of("x.md"), archived, waiting = waiting, blocked = blocked)

    @Test
    fun `a turn in progress hides what the track waits for`() {
        val both = track(waiting = "Decide", blocked = "Front: X")
        assertEquals(TrackStatus.WORKING, TrackStatus.of(both, TabActivity.WORKING))
        assertEquals(TrackStatus.PENDING, TrackStatus.of(both, TabActivity.OPEN))
        assertEquals(TrackStatus.PENDING, TrackStatus.of(track(), TabActivity.NEEDS_ACTION))
    }

    @Test
    fun `pending and blocked show with the tab closed`() {
        assertEquals(TrackStatus.PENDING, TrackStatus.of(track(waiting = "Decide"), TabActivity.CLOSED))
        assertEquals(TrackStatus.BLOCKED, TrackStatus.of(track(blocked = "Front: X"), TabActivity.CLOSED))
        assertEquals(TrackStatus.BLOCKED, TrackStatus.of(track(status = "blocked"), TabActivity.OPEN))
    }

    @Test
    fun `otherwise the tab decides`() {
        assertEquals(TrackStatus.BACKGROUND, TrackStatus.of(track(), TabActivity.BACKGROUND))
        assertEquals(TrackStatus.UNREAD, TrackStatus.of(track(), TabActivity.UNREAD))
        assertEquals(TrackStatus.IDLE, TrackStatus.of(track(), TabActivity.OPEN))
        assertEquals(TrackStatus.CLOSED, TrackStatus.of(track(), TabActivity.CLOSED))
        assertEquals(TrackStatus.ARCHIVED, TrackStatus.of(track(waiting = "Decide", archived = true), TabActivity.OPEN))
    }

    @Test
    fun `every status icon exists for both themes at one size`() {
        for (status in TrackStatus.entries.filter { it != TrackStatus.ARCHIVED }) {
            for (theme in listOf("", "_dark")) {
                val name = "/icons/status_${status.name.lowercase()}$theme.svg"
                val svg = assertNotNull(javaClass.getResource(name), name).let { javaClass.getResource(name)!!.readText() }
                assertTrue(svg.contains("""width="16" height="16" viewBox="0 0 16 16""""), name)
            }
        }
    }
}
