package dev.monaco.agenttracks

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import java.time.Instant

class BackgroundTasksTest {

    @TempDir
    lateinit var tmp: Path

    private val now = Instant.parse("2026-12-26T12:00:00Z")

    private fun command(id: String, at: String = "2026-12-26T11:50:00Z") =
        """{"type":"user","timestamp":"$at","toolUseResult":{"stdout":"","backgroundTaskId":"$id"}}""" + "\n"

    private fun agent(id: String) =
        """{"type":"user","timestamp":"2026-12-26T11:55:00Z","toolUseResult":{"isAsync":true,"status":"async_launched","agentId":"$id"}}""" + "\n"

    private fun ended(id: String, status: String = "completed") =
        """{"type":"queue-operation","operation":"enqueue","content":"<task-notification>\n<task-id>$id</task-id>\n<status>$status</status>"}""" + "\n"

    private val session = BackgroundTasks.Session(since = Instant.parse("2026-12-26T11:00:00Z"))

    private fun countAfter(text: String): Int {
        val file = tmp.resolve("s.jsonl")
        Files.writeString(file, text, CREATE, APPEND)
        session.refresh(file, now)
        return session.count
    }

    @Test
    fun `commands and subagents count until they end`() {
        assertEquals(2, countAfter(command("b1") + agent("a1")))
        assertEquals(1, countAfter(ended("b1")))
        assertEquals(0, countAfter(ended("a1", "killed")))
    }

    @Test
    fun `a task the session stops itself ends`() {
        val stop = """{"type":"assistant","message":{"content":[{"type":"text","text":"x"},{"type":"tool_use","name":"TaskStop","input":{"task_id":"b1"}}]}}"""
        assertEquals(1, countAfter(command("b1") + command("b2") + stop + "\n"))
    }

    @Test
    fun `a line is read once it is complete`() {
        val line = command("b1")
        assertEquals(0, countAfter(line.dropLast(10)))
        assertEquals(1, countAfter(line.takeLast(10)))
    }

    @Test
    fun `an event without a status does not end a task`() {
        assertEquals(1, countAfter(command("b1") + ended("b1").replace("<status>completed</status>", "<event>x</event>")))
    }

    @Test
    fun `a tool result that quotes a notification changes nothing`() {
        val quote = """{"type":"user","toolUseResult":{"stdout":"<task-notification><task-id>b1</task-id><status>completed"}}""" + "\n"
        assertEquals(1, countAfter(command("b1") + quote))
    }

    @Test
    fun `tasks from before the IDE started or too old do not count`() {
        assertEquals(0, countAfter(command("b1", at = "2026-12-26T10:59:00Z")))
        val longRunning = BackgroundTasks.Session(since = Instant.EPOCH)
        longRunning.refresh(tmp.resolve("s.jsonl"), now.plusSeconds(4 * 3600))
        assertEquals(0, longRunning.count)
    }
}
