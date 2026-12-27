package dev.monaco.agenttracks

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.OffsetDateTime

class StartRequestsTest {

    @TempDir
    lateinit var tmp: Path

    private val created = OffsetDateTime.parse("2026-12-26T10:00:00-03:00")

    private fun request(status: String = "pending", track: String = "performance", kind: String = "start"): StartRequest? {
        val file = tmp.resolve("1-performance.json")
        Files.writeString(
            file,
            """{"track":"$track","from":"benchmark","text":"a \"b\"","created_at":"$created","status":"$status","kind":"$kind"}""",
        )
        return StartRequest.parse(file)
    }

    private fun step(status: String, seconds: Long, activity: TabActivity?, kind: String = "start") =
        StartRequests.nextStep(request(status, kind = kind)!!, created.plusSeconds(seconds), activity)

    @Test
    fun `a reload reaches only open sessions, waits for a long turn and never asks the user`() {
        assertEquals(StartStep.SEND, step("pending", 1, TabActivity.OPEN, "reload"))
        assertEquals(StartStep.NOT_OPEN, step("pending", 6, null, "reload"))
        assertEquals(StartStep.WAIT, step("pending", 3600, TabActivity.WORKING, "reload"))
        assertEquals(StartStep.SEND, step("pending", 3600, TabActivity.OPEN, "reload"))
        assertEquals(StartStep.DROP, step("pending", 3 * 3600, TabActivity.WORKING, "reload"))
        assertEquals(StartStep.WAIT, step("closed", 60, null, "reload"))
    }

    @Test
    fun `an idle track starts at once and a busy one when it finishes`() {
        assertEquals(StartStep.SEND, step("pending", 1, TabActivity.OPEN))
        assertEquals(StartStep.WAIT, step("pending", 60, TabActivity.WORKING))
        assertEquals(StartStep.WAIT, step("pending", 60, TabActivity.NEEDS_ACTION))
        assertEquals(StartStep.SEND, step("pending", 61, TabActivity.UNREAD))
        assertEquals(StartStep.SEND, step("pending", 61, TabActivity.BACKGROUND))
    }

    @Test
    fun `a project without the tab lets another one take the request first`() {
        assertEquals(StartStep.WAIT, step("pending", 2, null))
        assertEquals(StartStep.SEND, step("pending", 6, null))
    }

    @Test
    fun `an old request needs the user again`() {
        assertEquals(StartStep.ASK_USER, step("pending", 3600, TabActivity.OPEN))
        assertEquals(StartStep.WAIT, step("asked", 3600, TabActivity.OPEN))
    }

    @Test
    fun `a sent request that nobody accepts is reported once`() {
        assertEquals(StartStep.WAIT, step("sent", 30, TabActivity.OPEN))
        assertEquals(StartStep.WAIT, step("sent", 200, TabActivity.WORKING))
        assertEquals(StartStep.REPORT_UNANSWERED, step("sent", 200, TabActivity.OPEN))
        assertEquals(StartStep.WAIT, step("unanswered", 300, TabActivity.OPEN))
    }

    @Test
    fun `marking keeps the request and never brings back an accepted one`() {
        val request = request()!!
        request.mark(StartRequest.SENT)
        val sent = StartRequest.parse(request.file)!!
        assertEquals("sent", sent.status)
        assertEquals("a \"b\"", sent.text)
        Files.delete(request.file)
        request.mark(StartRequest.UNANSWERED)
        assertFalse(Files.exists(request.file))
    }

    @Test
    fun `a track name that is not a slug is refused`() {
        assertNull(request(track = "../x"))
        assertNull(request(track = "x; rm"))
    }
}
