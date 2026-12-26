package dev.monaco.agenttracks

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** Finds work that more than one track holds: the same claim, worktree or changed file. */
internal object TrackConflicts {
    /**
     * Returns the conflicts of each track slug. [changedFiles] maps a worktree path to the files it changes,
     * each qualified by its repository.
     */
    fun find(tracks: List<AgentTrack>, changedFiles: Map<String, Set<String>>): Map<String, List<String>> {
        val active = tracks.filter { !it.archived }
        val result = linkedMapOf<String, MutableList<String>>()
        for ((i, a) in active.withIndex()) {
            for (b in active.drop(i + 1)) {
                val shared = a.claims.intersect(b.claims.toSet()).toMutableList()
                shared += a.worktrees.map { it.path }.intersect(b.worktrees.map { it.path }.toSet())
                    .map { "worktree ${it.substringAfterLast('/')}" }
                val files = filesOf(a, changedFiles).intersect(filesOf(b, changedFiles)).sorted()
                if (files.isNotEmpty()) {
                    val more = if (files.size > 1) " +${files.size - 1}" else ""
                    shared += files.first().substringAfterLast('/') + more
                }
                if (shared.isEmpty()) continue
                val what = shared.joinToString(", ")
                result.getOrPut(a.track) { mutableListOf() } += "${b.title}: $what"
                result.getOrPut(b.track) { mutableListOf() } += "${a.title}: $what"
            }
        }
        return result
    }

    private fun filesOf(track: AgentTrack, changedFiles: Map<String, Set<String>>): Set<String> =
        track.worktrees.flatMapTo(mutableSetOf()) { changedFiles[it.path].orEmpty() }

    /** Reads what each worktree changes against its base branch, uncommitted work included. Runs git. */
    fun readChangedFiles(tracks: List<AgentTrack>): Map<String, Set<String>> =
        tracks.filter { !it.archived }.flatMap { it.worktrees }.map { it.path }.distinct()
            .filter { it.isNotBlank() && Files.isDirectory(Path.of(it)) }
            .associateWith { path ->
                val repo = git(path, "rev-parse", "--path-format=absolute", "--git-common-dir")?.firstOrNull().orEmpty()
                val committed = baseBranch(path)?.let { git(path, "diff", "--name-only", "$it...HEAD") }.orEmpty()
                val uncommitted = git(path, "diff", "--name-only", "HEAD").orEmpty() +
                    git(path, "ls-files", "--others", "--exclude-standard").orEmpty()
                (committed + uncommitted).mapTo(mutableSetOf()) { "$repo:$it" }
            }

    // Branches may start from dev while the default branch is main, so compare with the nearest one.
    internal fun baseBranch(dir: String): String? =
        listOf("origin/HEAD", "origin/dev", "origin/develop", "origin/master", "origin/main")
            .mapNotNull { base ->
                git(dir, "rev-list", "--count", "$base..HEAD")?.firstOrNull()?.toIntOrNull()?.let { base to it }
            }
            .minByOrNull { it.second }?.first

    private fun git(dir: String, vararg args: String): List<String>? = runCatching {
        val process = ProcessBuilder("git", "-C", dir, *args)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        val lines = process.inputStream.bufferedReader().readLines().filter { it.isNotBlank() }
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return null
        }
        lines.takeIf { process.exitValue() == 0 }
    }.getOrNull()
}
