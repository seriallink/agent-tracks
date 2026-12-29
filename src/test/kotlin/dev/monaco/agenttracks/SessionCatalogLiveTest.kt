package dev.monaco.agenttracks

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Path

class SessionCatalogLiveTest {
    /** Lists the real sessions of a workspace; set AGENT_TRACKS_SCOPE to its folder. */
    @Test
    @EnabledIfEnvironmentVariable(named = "AGENT_TRACKS_SCOPE", matches = ".+")
    fun `the sessions of a real workspace are listed`() {
        val start = System.nanoTime()
        val sessions = SessionCatalog.list(Path.of(System.getenv("AGENT_TRACKS_SCOPE")))
        println("first read ${(System.nanoTime() - start) / 1_000_000} ms")
        val again = System.nanoTime()
        SessionCatalog.list(Path.of(System.getenv("AGENT_TRACKS_SCOPE")))
        println("second read ${(System.nanoTime() - again) / 1_000_000} ms")
        for ((key, group) in sessions.groupBy { "${it.agent} automatic=${it.automatic}" }) println("$key: ${group.size}")
        sessions.filter { !it.automatic }.take(40).forEach { println("${it.agent} ${it.updated.toString().take(16)} ${it.title}") }
    }
}
