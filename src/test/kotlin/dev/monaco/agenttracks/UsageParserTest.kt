package dev.monaco.agenttracks

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

class UsageParserTest {

    @Test
    fun `parseAgyUsage parses tab-separated quota lines with reset timestamps`() {
        val now = Instant.parse("2026-12-21T00:00:00Z")
        val raw = """
            Gemini Models	Weekly Limit Remaining	55%	2026-12-23T20:21:46Z
            Gemini Models	Five Hour Limit Remaining	41%	2026-12-21T02:12:08Z
            Claude and GPT models	Weekly Limit Remaining	50%	2026-12-27T01:55:08Z
            Claude and GPT models	Five Hour Limit Remaining	100%	
        """.trimIndent()

        val bars = UsageService.parseAgyUsage(raw, now)
        assertEquals(4, bars.size)

        assertEquals("Gemini Models · Weekly limit", bars[0].label)
        assertEquals(45, bars[0].usedPercent)
        assertEquals("55% left", bars[0].detail)
        assertEquals("Resets in 2d 20h", bars[0].resetText)

        assertEquals("Gemini Models · 5h limit", bars[1].label)
        assertEquals(59, bars[1].usedPercent)
        assertEquals("41% left", bars[1].detail)
        assertEquals("Resets in 2h 12m", bars[1].resetText)

        assertEquals("Claude and GPT models · 5h limit", bars[3].label)
        assertEquals(0, bars[3].usedPercent)
        assertEquals("100% left", bars[3].detail)
        assertEquals("", bars[3].resetText)
    }

    @Test
    fun `parseCodexRateLimits extracts primary 5h and secondary weekly windows`() {
        val now = Instant.ofEpochSecond(1797813600)
        val line = """
            {"type":"event_msg","payload":{"type":"token_count","rate_limits":{"limit_id":"codex","primary":{"used_percent":2.0,"window_minutes":300,"resets_at":1797830733},"secondary":{"used_percent":32.0,"window_minutes":10080,"resets_at":1798331190},"plan_type":"plus"}}}
        """.trimIndent()

        val (plan, bars) = UsageService.parseCodexRateLimits(line, now)
        assertEquals("Plus", plan)
        assertEquals(2, bars.size)

        assertEquals("5-hour limit", bars[0].label)
        assertEquals(2, bars[0].usedPercent)
        assertEquals("98% left", bars[0].detail)
        assertEquals("Resets in 4h 45m", bars[0].resetText)

        assertEquals("Weekly limit", bars[1].label)
        assertEquals(32, bars[1].usedPercent)
        assertEquals("68% left", bars[1].detail)
        assertEquals("Resets in 5d 23h", bars[1].resetText)
    }

    @Test
    fun `parseCopilotUsage parses premium_interactions credits and plan`() {
        val now = Instant.parse("2026-12-21T00:00:00Z")
        val json = """
            {
              "access_type_sku": "plus_monthly_subscriber_quota",
              "copilot_plan": "individual_pro",
              "quota_reset_date_utc": "2027-01-01T00:00:00.000Z",
              "quota_snapshots": {
                "premium_interactions": {
                  "percent_remaining": 99.8,
                  "credits_used": 9,
                  "remaining": 6990,
                  "entitlement": 7000
                }
              }
            }
        """.trimIndent()

        val (plan, bars) = UsageService.parseCopilotUsage(json, now)
        assertEquals("Pro+", plan)
        assertEquals(1, bars.size)
        assertEquals("Included AI credits", bars[0].label)
        assertEquals(0, bars[0].usedPercent)
        assertEquals("9 / 7,000 credits (99.8% left)", bars[0].detail)
        assertTrue(bars[0].resetText.startsWith("Resets in 11d 0h"))
    }

    @Test
    fun `parseClaudeRateLimitNotice extracts weekly limit reset text`() {
        val log = """{"content":"You've hit your weekly limit · resets Dec 21, 3am (America/Sao_Paulo) (error type rate_limit)"}"""
        val hit = UsageService.parseClaudeRateLimitNotice(log)
        assertNotNull(hit)
        assertEquals("Weekly limit", hit?.first)
        assertTrue(hit!!.second.startsWith("Resets Dec 21, 3am"))
    }
}
