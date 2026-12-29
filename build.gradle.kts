import java.util.Properties

plugins {
    id("org.jetbrains.kotlin.jvm") version "2.4.0"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "dev.monaco"
version = "0.25.0"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        val localProps = Properties().apply {
            val f = rootProject.file("local.properties")
            if (f.exists()) f.inputStream().use { load(it) }
        }
        val localIde = localProps.getProperty("localIdePath")
            ?: providers.gradleProperty("localIdePath").orNull
        if (!localIde.isNullOrBlank() && file(localIde).exists()) {
            local(localIde)
        } else {
            goland("2025.1")
        }
    }
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}

kotlin {
    jvmToolchain(21)
}

intellijPlatform {
    pluginConfiguration {
        id = "dev.monaco.agent-tracks"
        name = "Agent Tracks"
        version = project.version.toString()
        description = """
            <p>Control panel for shared AI agent work tracks stored in <code>.agents/tracks/*.md</code>
            across <b>Claude Code</b>, <b>Codex</b>, <b>Antigravity</b> and <b>GitHub Copilot</b>.</p>

            <h3>How it finds tracks</h3>
            <p>Looks for <code>.agents/tracks/</code> in the open project root first, then in its parent folder
            (supports multi-repo workspaces). Reloads automatically when track files change on disk.</p>

            <h3>Indicators (live Status column)</h3>
            <ul>
              <li><b>Pending</b> (orange): the track waits for your decision, or its session for an approval; see the Reason column.</li>
              <li><b>Blocked</b> (red): someone else, or other work, holds the track up; see the Reason column.</li>
              <li><b>Working</b> (green): the agent is currently running.</li>
              <li><b>Unread</b> (blue): the agent finished in the background and has an unread reply.</li>
              <li><b>Idle</b>: the active owner's tab is open and ready.</li>
              <li><b>Closed</b> (gray): the tab is closed; double-click to reopen or start a session with <code>/track take &lt;track&gt;</code>.</li>
              <li><b>Archived</b> (gray): track moved to <code>.agents/tracks/archive/</code>.</li>
              <li><b>Worktrees</b>: number of git worktrees listed in the track's frontmatter.</li>
            </ul>

            <h3>Toolbar actions</h3>
            <ul>
              <li><b>Reload Session</b>: have the open session read its track and the rules again.</li>
              <li><b>New Track (+)</b>: create a new <code>.agents/tracks/&lt;slug&gt;.md</code> file.</li>
              <li><b>Import Open Tabs</b>: create missing track files from currently open Claude Code and Air tabs.</li>
              <li><b>Open Agent Tab</b> (or <b>double-click</b>): focus the owner's tab, reopen it if closed, or open a new session with <code>/track take &lt;track&gt;</code> copied.</li>
              <li><b>Switch Agent</b>: change owner, copy <code>/track take &lt;track&gt;</code>, and focus/open the new agent's tab.</li>
              <li><b>Edit Track (.md)</b>: open the track's markdown file in the editor.</li>
              <li><b>Archive / Restore</b>: move a track to or from <code>.agents/tracks/archive/</code>.</li>
              <li><b>Show Archived</b> (clock icon): toggle archived tracks in the table and search.</li>
              <li><b>Columns</b> (gear icon, or right-click table header): show/hide columns (saved across restarts).</li>
              <li><b>Diagnostics</b> (eye icon): inspect detected agent tabs and ToolWindows.</li>
            </ul>

            <h3>Right-click menu</h3>
            <ul>
              <li><b>Focus / Open Tab</b>, <b>Switch Agent...</b>, <b>Close Other Agent Tabs</b> (closes duplicate inactive tabs for that track).</li>
              <li><b>Copy '/track save &lt;track&gt;'</b> and <b>Copy '/track take &lt;track&gt;'</b>.</li>
              <li><b>Open Track File (.md)</b>, <b>Rename Track...</b>, <b>Archive / Restore Track</b>, <b>Delete Track...</b>.</li>
            </ul>

            <h3>Search filter</h3>
            <p>Type to filter by track name, owner, status, goal, branch/worktree, or the keywords
            <code>open</code>, <code>closed</code> and <code>archived</code>.</p>

            <h3>Changing agents</h3>
            <ol>
              <li>In the current agent, run <code>/track save &lt;track&gt;</code>.</li>
              <li>Click <b>Switch Agent</b> on the track and pick the next agent.</li>
              <li>Paste <code>/track take &lt;track&gt;</code> (already copied) into the new agent's tab.</li>
            </ol>
        """.trimIndent()
        ideaVersion {
            sinceBuild = "243"
            untilBuild = provider { null }
        }
    }
    buildSearchableOptions = false
}

val generateUpdatePluginsXml by tasks.registering {
    val distDir = layout.buildDirectory.dir("distributions")
    val pluginVersion = project.version.toString()
    val zipName = "${project.name}-$pluginVersion.zip"
    outputs.file(distDir.map { it.file("updatePlugins.xml") })
    doLast {
        val dir = distDir.get().asFile
        dir.mkdirs()
        val zipFile = dir.resolve(zipName)
        val zipUri = zipFile.toURI().toString()
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <plugins>
              <plugin id="dev.monaco.agent-tracks" url="$zipUri" version="$pluginVersion">
                <idea-version since-build="243"/>
                <name>Agent Tracks</name>
                <description>Control panel for shared AI agent work tracks (.agents/tracks/*.md) across Claude Code, Codex, Antigravity and GitHub Copilot.</description>
              </plugin>
            </plugins>
        """.trimIndent() + "\n"
        dir.resolve("updatePlugins.xml").writeText(xml)
    }
}

tasks.named("buildPlugin") {
    finalizedBy(generateUpdatePluginsXml)
}
