package dev.monaco.agenttracks

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import kotlinx.coroutines.delay
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.OffsetDateTime
import kotlin.io.path.exists
import kotlin.io.path.extension
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * A request, written by `sessions.mjs start`, to have [track] begin what [from] left in its inbox, or, when
 * [reload] is set, by `sessions.mjs reload`, to have its session only read the rules again. The file is only the
 * bell: the plugin sends a fixed command, and the track deletes the file when it accepts.
 */
internal data class StartRequest(
    val file: Path,
    val track: String,
    val from: String,
    val text: String,
    val createdAt: OffsetDateTime,
    val status: String,
    val sentAt: OffsetDateTime?,
    val reload: Boolean = false,
) {
    companion object {
        const val PENDING = "pending"
        const val ASKED = "asked"
        const val SENT = "sent"
        const val UNANSWERED = "unanswered"

        /** Nothing to reload: the track has no open session. */
        const val CLOSED = "closed"

        fun parse(file: Path): StartRequest? = runCatching {
            val json = JsonParser.parseString(file.readText()).asJsonObject
            fun text(key: String) = json.get(key)?.asString.orEmpty()
            StartRequest(
                file,
                text("track"),
                text("from"),
                text("text"),
                OffsetDateTime.parse(text("created_at")),
                text("status").ifEmpty { PENDING },
                text("sent_at").takeIf { it.isNotEmpty() }?.let(OffsetDateTime::parse),
                reload = text("kind") == "reload",
            )
        }.getOrNull()?.takeIf { TrackParser.slugify(it.track) == it.track }
    }

    fun mark(status: String) {
        // The track may have accepted it, and so deleted the file, in the meantime.
        if (!file.exists()) return
        val json: JsonObject = JsonParser.parseString(file.readText()).asJsonObject
        json.addProperty("status", status)
        if (status == SENT) json.addProperty("sent_at", TrackParser.nowIso())
        file.writeText(json.toString())
    }
}

internal enum class StartStep { WAIT, ASK_USER, SEND, REPORT_UNANSWERED, NOT_OPEN, DROP }

/** Watches the requests of the project's tracks for as long as the project is open. */
internal class StartRequests : ProjectActivity {
    /** While a page loads, another tab is selected; the next request waits, or the user's tab would be lost. */
    private var sendingUntil = 0L

    override suspend fun execute(project: Project) {
        while (!project.isDisposed) {
            runCatching { poll(project) }.onFailure { LOG.warn("AgentTracks: could not read the start requests", it) }
            delay(POLL_MS)
        }
    }

    private fun poll(project: Project) {
        val tracksDir = TrackService.getInstance(project).resolveTracksDir() ?: return
        val folder = tracksDir.resolve(FOLDER)
        if (!Files.isDirectory(folder)) return
        val requests = Files.list(folder).use { files ->
            files.filter { it.extension == "json" }.sorted().toList()
        }.mapNotNull(StartRequest::parse)
        if (requests.isEmpty()) return
        ApplicationManager.getApplication().invokeAndWait {
            if (!project.isDisposed) requests.forEach { handle(project, tracksDir, it) }
        }
    }

    private fun handle(project: Project, tracksDir: Path, request: StartRequest) {
        val file = tracksDir.resolve("${request.track}.md")
        val track = runCatching { TrackParser.parse(file) }.getOrNull() ?: return
        val tab = TabNavigator.findOpenTab(project, track)
        when (nextStep(request, OffsetDateTime.now(), tab?.activity)) {
            StartStep.WAIT -> Unit
            StartStep.SEND -> if (System.currentTimeMillis() > sendingUntil) send(project, track, request)
            StartStep.NOT_OPEN -> request.mark(StartRequest.CLOSED)
            StartStep.DROP -> Files.deleteIfExists(request.file)
            StartStep.ASK_USER -> {
                request.mark(StartRequest.ASKED)
                notify(project, "${request.from} asked ${track.title} to start: ${request.text}", "Start") {
                    send(project, track, request)
                }
            }
            StartStep.REPORT_UNANSWERED -> {
                request.mark(StartRequest.UNANSWERED)
                notify(
                    project,
                    (if (request.reload) "${track.title} did not reload." else "${track.title} did not start what ${request.from} asked.") +
                        " Its message box may hold a draft of yours.",
                    "Try Again",
                ) { send(project, track, request) }
            }
        }
    }

    private fun send(project: Project, track: AgentTrack, request: StartRequest) {
        request.mark(StartRequest.SENT)
        val verb = if (request.reload) "reload" else "start"
        val command = "/track $verb ${track.track}"
        LOG.info("AgentTracks: '${request.from}' sends '$command'")
        if (track.owner == "claude") {
            sendingUntil = System.currentTimeMillis() + MAX_SEND_MS
            TabNavigator.sendToClaudeTrack(project, track, command) { sendingUntil = 0L }
            if (!request.reload) notify(project, "${request.from} started ${track.title}: ${request.text}")
        } else {
            TabNavigator.focusOrOpenForTrack(project, track)
            TabNavigator.copyToClipboard(command)
            notify(project, "${request.from} asks ${track.title} to start: ${request.text}. Paste $command in its session.")
        }
    }

    private fun notify(project: Project, text: String, action: String? = null, run: () -> Unit = {}) {
        val notification = NotificationGroupManager.getInstance().getNotificationGroup("Agent Tracks")
            .createNotification("Agent Tracks", com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(text), NotificationType.INFORMATION)
        if (action != null) notification.addAction(NotificationAction.createSimpleExpiring(action, run))
        notification.notify(project)
    }

    companion object {
        private val LOG = Logger.getInstance(StartRequests::class.java)
        const val FOLDER = ".requests"
        private const val POLL_MS = 2_000L
        private const val MAX_SEND_MS = 40_000L

        /** The user agreed to start now, so a request that waited longer needs their word again. */
        private val FRESH: Duration = Duration.ofMinutes(10)

        /** Reading the rules is harmless later too, so a reload may wait for a long turn to end. */
        private val RELOAD_FRESH: Duration = Duration.ofHours(2)
        private val ANSWER_TIME: Duration = Duration.ofSeconds(90)

        /** Two projects can share a tracks folder; the one that has the tab open goes first. */
        private val HEAD_START: Duration = Duration.ofSeconds(5)

        /** [activity] is that of the track's open tab, null when it has none in this project. */
        fun nextStep(request: StartRequest, now: OffsetDateTime, activity: TabActivity?): StartStep {
            val age = Duration.between(request.createdAt, now)
            return when (request.status) {
                StartRequest.PENDING -> when {
                    request.reload && age > RELOAD_FRESH -> StartStep.DROP
                    // Sending to a busy session could press its stop button.
                    activity == TabActivity.WORKING || activity == TabActivity.NEEDS_ACTION -> StartStep.WAIT
                    activity == null && age < HEAD_START -> StartStep.WAIT
                    request.reload -> if (activity == null) StartStep.NOT_OPEN else StartStep.SEND
                    age > FRESH -> StartStep.ASK_USER
                    else -> StartStep.SEND
                }
                StartRequest.SENT -> {
                    val waited = Duration.between(request.sentAt ?: request.createdAt, now)
                    val busy = activity == TabActivity.WORKING || activity == TabActivity.NEEDS_ACTION
                    if (waited > ANSWER_TIME && !busy) StartStep.REPORT_UNANSWERED else StartStep.WAIT
                }
                else -> StartStep.WAIT
            }
        }
    }
}
