package dev.monaco.agenttracks

import com.intellij.openapi.util.IconLoader
import com.intellij.ui.JBColor
import java.awt.Color
import javax.swing.Icon

/** What the Status column shows. The icons share one shape and size and differ in their symbol and color. */
internal enum class TrackStatus(val label: String, private val iconName: String?, val color: JBColor?) {
    PENDING("Pending", "pending", JBColor(Color(0xC66900), Color(0xFFAB40))),
    BLOCKED("Blocked", "blocked", JBColor(Color(0xC62828), Color(0xEF5350))),
    WORKING("Working", "working", JBColor(Color(0x2E7D32), Color(0x81C784))),
    BACKGROUND("Background", "background", JBColor(Color(0x2E7D32), Color(0x81C784))),
    UNREAD("Unread", "unread", JBColor(Color(0x1976D2), Color(0x64B5F6))),

    /** Null uses the color of the table. */
    IDLE("Idle", "idle", null),
    CLOSED("Closed", "closed", JBColor.GRAY),
    ARCHIVED("Archived", null, JBColor.GRAY);

    val icon: Icon? by lazy {
        iconName?.let { IconLoader.getIcon("/icons/status_$it.svg", TrackStatus::class.java) }
    }

    companion object {
        /** A turn in progress comes first; then what the user has to do, what others hold up, and the tab. */
        fun of(track: AgentTrack, activity: TabActivity): TrackStatus = when {
            track.archived -> ARCHIVED
            activity == TabActivity.NEEDS_ACTION -> PENDING
            activity == TabActivity.WORKING -> WORKING
            track.waiting.isNotEmpty() -> PENDING
            track.blocked.isNotEmpty() || track.status == "blocked" -> BLOCKED
            activity == TabActivity.BACKGROUND -> BACKGROUND
            activity == TabActivity.UNREAD -> UNREAD
            activity == TabActivity.OPEN -> IDLE
            else -> CLOSED
        }
    }
}
