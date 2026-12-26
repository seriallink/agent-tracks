package dev.monaco.agenttracks

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.CopyOnWriteArrayList

@Service(Service.Level.PROJECT)
class TrackService(private val project: Project) : Disposable {
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    init {
        val conn = project.messageBus.connect(this)
        conn.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: MutableList<out VFileEvent>) {
                val tracksDir = resolveTracksDir() ?: return
                val prefix = tracksDir.toAbsolutePath().normalize().toString().replace("\\", "/").lowercase()
                val relevant = events.any { ev ->
                    ev.path.replace("\\", "/").lowercase().startsWith(prefix)
                }
                if (relevant) notifyListeners()
            }
        })
    }

    fun addListener(listener: () -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    fun notifyListeners() {
        listeners.forEach { it() }
    }

    /**
     * Resolves `.agents/tracks` in the project base directory first, then in its parent
     * directory (which supports multi-repo workspaces like `gql-go/graphql` -> `gql-go/.agents/tracks`).
     */
    fun resolveTracksDir(): Path? {
        val basePath = project.basePath ?: return null
        val base = Paths.get(basePath).toAbsolutePath().normalize()
        val direct = base.resolve(".agents").resolve("tracks")
        if (Files.isDirectory(direct)) return direct

        val parent = base.parent
        if (parent != null) {
            val parentTracks = parent.resolve(".agents").resolve("tracks")
            if (Files.isDirectory(parentTracks)) return parentTracks
            val parentAgents = parent.resolve(".agents")
            if (Files.isDirectory(parentAgents)) return parentTracks
        }
        return direct
    }

    /** Changes whenever a file of the tracks folder does. */
    fun tracksStamp(): Any? = runCatching {
        val dir = resolveTracksDir() ?: return null
        Files.list(dir).use { files -> files.toList().associateWith { Files.getLastModifiedTime(it) } }
    }.getOrNull()

    fun loadTracks(includeArchived: Boolean = false): List<AgentTrack> {
        val dir = resolveTracksDir() ?: return emptyList()
        val result = mutableListOf<AgentTrack>()
        fun loadDir(folder: Path, archived: Boolean) {
            if (!Files.isDirectory(folder)) return
            Files.list(folder).use { stream ->
                stream.forEach { path ->
                    val name = path.fileName.toString()
                    if (Files.isRegularFile(path) &&
                        name.endsWith(".md") &&
                        !name.endsWith(".context.md", ignoreCase = true) &&
                        !name.equals("README.md", ignoreCase = true)
                    ) {
                        runCatching { TrackParser.parse(path, archived) }.onSuccess { result.add(it) }
                    }
                }
            }
        }
        loadDir(dir, false)
        if (includeArchived) {
            loadDir(dir.resolve("archive"), true)
        }
        return result.sortedWith(compareBy<AgentTrack> { it.archived }.thenBy { it.title.lowercase() })
    }

    override fun dispose() {
        listeners.clear()
    }

    companion object {
        fun getInstance(project: Project): TrackService = project.getService(TrackService::class.java)
    }
}
