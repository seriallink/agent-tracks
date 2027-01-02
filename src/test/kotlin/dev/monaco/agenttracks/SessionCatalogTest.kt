package dev.monaco.agenttracks

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class SessionCatalogTest {

    @TempDir
    lateinit var tmp: Path

    private val id = "0bdf5b01-bfcd-4e9d-b4e4-4cd145d40b80"

    private fun user(text: String) =
        """{"parentUuid":null,"isSidechain":false,"type":"user","message":{"role":"user","content":${quote(text)}}}"""

    private fun quote(text: String) = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""

    private fun claude(vararg lines: String): AgentSession {
        val file = tmp.resolve("$id.jsonl")
        Files.writeString(file, lines.joinToString("\n") + "\n")
        return SessionCatalog.readClaude(file)!!
    }

    @Test
    fun `a claude session is listed by its last name`() {
        val session = claude(
            user("first"),
            """{"type":"ai-title","aiTitle":"Generated"}""",
            """{"type":"custom-title","customTitle":"Old"}""",
            """{"type":"custom-title","customTitle":"New \"name\""}""",
        )
        assertEquals(AgentSession("claude", id, "New \"name\"", session.updated, automatic = false), session)
    }

    @Test
    fun `a session without a name shows its first prompt, without what the IDE adds`() {
        val opened = "<ide_opened_file>The user opened a.go</ide_opened_file>\nFix   the bug"
        assertEquals("Fix the bug", claude(user(opened), user("and this")).title)
        assertEquals(
            "/track take docs",
            claude(user("<command-message>track</command-message> <command-name>/track</command-name> <command-args>take docs</command-args>")).title,
        )
        assertEquals(80, SessionCatalog.promptAsTitle("x".repeat(200)).length)
    }

    @Test
    fun `one prompt and no name is an automatic run`() {
        assertTrue(claude(user("Review the change")).automatic)
        assertFalse(claude(user("Review the change"), user("go on")).automatic)
        assertFalse(claude(user("Review the change"), """{"type":"ai-title","aiTitle":"Review"}""").automatic)
        val toolResult = """{"parentUuid":"a","type":"user","toolUseResult":{},"message":{"content":[{"type":"text","text":"x"}]}}"""
        assertTrue(claude(user("Review the change"), toolResult).automatic)
    }

    private fun codex(name: String, meta: String, vararg lines: String): AgentSession? {
        val file = tmp.resolve("rollout-2026-12-26T20-48-23-$name.jsonl")
        Files.writeString(file, (listOf("""{"type":"session_meta","payload":{$meta}}""") + lines).joinToString("\n") + "\n")
        return SessionCatalog.readCodex(file, Path.of("C:/work/app"))
    }

    @Test
    fun `codex sessions of the workspace are listed, and exec runs are automatic`() {
        val prompt = """{"type":"event_msg","payload":{"type":"item_completed","item":{"type":"UserMessage","content":[{"type":"text","text":"Fix it"}]}}}"""
        val session = codex(id, """"cwd":"C:\\work\\app\\.worktrees\\x","originator":"air-plugin:goland"""", prompt)!!
        assertEquals(listOf("codex", id, "Fix it", false), listOf(session.agent, session.id, session.title, session.automatic))
        assertTrue(codex(id, """"cwd":"C:\\work\\app","originator":"codex_exec"""")!!.automatic)
        assertNull(codex(id, """"cwd":"C:\\work\\application","originator":"x""""))
        assertNull(codex(id, """"cwd":"C:\\work\\app","parent_thread_id":"p""""))
        val imported = """{"type":"event_msg","payload":{"type":"task_started","turn_id":"external-import-turn-1"}}"""
        assertNull(codex(id, """"cwd":"C:\\work\\app","originator":"Codex Desktop"""", imported))
    }

    @Test
    fun `each open project lists its own codex sessions`() {
        val rollouts = Files.createDirectories(tmp.resolve("sessions/2026/12/27"))
        Files.writeString(
            rollouts.resolve("rollout-2026-12-27T08-57-20-$id.jsonl"),
            """{"type":"session_meta","payload":{"cwd":"C:\\work\\app","originator":"air-plugin:goland"}}""" + "\n",
        )
        fun listed(scope: String) = SessionCatalog.list(Path.of(scope), claudeHome = tmp, codexHome = tmp).map { it.id }
        assertTrue(listed("C:/work/other").isEmpty())
        assertEquals(listOf(id), listed("C:/work/app"))
        assertTrue(listed("C:/work/other").isEmpty())
    }

    private fun track(slug: String, owner: String = "claude", sessionId: String = "") =
        AgentTrack(slug, slug.replaceFirstChar { it.uppercase() }, owner, "active", "", TrackSession(owner, "", sessionId), emptyList(), "", Path.of("$slug.md"))

    @Test
    fun `a session belongs to the track that stores it, then to the one with its title`() {
        val session = AgentSession("claude", id, "Docs", java.time.Instant.EPOCH, automatic = false)
        val other = "11111111-2222-3333-4444-555555555555"
        val byId = track("fixes", sessionId = id)
        assertEquals(byId, SessionCatalog.trackOf(session, listOf(track("docs"), byId), emptyMap()))
        assertEquals("fixes", SessionCatalog.trackOf(session, listOf(track("docs"), track("fixes")), mapOf("fixes" to setOf(id)))?.track)
        assertEquals("docs", SessionCatalog.trackOf(session, listOf(track("docs")), emptyMap())?.track)
        // The Docs track is tied to another session, so sharing the title is not enough.
        assertNull(SessionCatalog.trackOf(session, listOf(track("docs", sessionId = other)), emptyMap()))
        assertNull(SessionCatalog.trackOf(session, listOf(track("docs", owner = "codex")), emptyMap()))
    }

    @Test
    fun `air ids are read from every workspace`() {
        val folder = Files.createDirectories(tmp.resolve("session-identities/4de76426"))
        Files.writeString(
            folder.resolve("session-identities.json"),
            """{"registrations":[{"localSessionId":"local:a","currentAgentIdentity":{"namespaceId":"codex","sessionId":"$id"},"updatedAt":1}]}""",
        )
        assertEquals(mapOf(id to "local:a"), SessionCatalog.airLocalIds(tmp))
        assertTrue(SessionCatalog.airLocalIds(tmp.resolve("missing")).isEmpty())
    }
}
