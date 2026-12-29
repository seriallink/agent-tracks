# Agent Tracks

A lightweight JetBrains IDE plugin (built for GoLand 2026.3+ with JetBrains Air
and Claude Code GUI) that manages shared AI agent work tracks stored in
`.agents/tracks/*.md` across **Claude Code**, **Codex**, **Antigravity**, and
**GitHub Copilot**.

## Why

When alternating work tracks (`Features`, `Fixes`, `Docs`, `Tests`, etc.) across
multiple AI coding agents, keeping one tab per agent per track quickly explodes
the editor tab bar. **Agent Tracks** gives you a single Tool Window showing each
track, its current owner, live activity, and linked git worktrees.

## Features

- **Automatic track discovery:** resolves `.agents/tracks/` in the open project
  root or its parent directory (for multi-repo workspaces) and reloads on disk
  changes.
- **Live `Status` column:** shows `Pending` (orange), `Blocked` (red), `Working` (green),
  `Background` (green, commands or subagents still running after the turn),
  `Unread` (blue), `Idle`, and `Closed` by reading live tab state from Claude
  Code and JetBrains Air.
- **Sessions tab:** every Claude Code and Codex session of the workspace, with the
  track it belongs to. **Make Track** creates a track for a session and has the
  session propose its goal and scope; **Link to Track** ties it to an existing one;
  double-click opens it. Runs no one opened, such as reviews, are hidden by default.
- **Skills tab:** the skills of the project, of its workspace and, on request, of
  your user folder, each listed once. Select one to read its description and
  sections; **Run** and **Run with Arguments** ask in which track or agent tab, with
  the focused one selected, and send `/name`; open its `SKILL.md` or its folder.
- **`Reason` column:** why a track does not go on. `Pending` is up to you: a decision
  recorded with `sessions.mjs wait`, or an approval in its tab. `Blocked` is up to
  someone else, recorded with `sessions.mjs block`, with the days it has lasted.
- **`Now` and `Conflicts` columns:** show what each track is doing, and warn when
  two tracks claim the same issue, pull request or advisory, list the same
  worktree, or change the same file in different worktrees.
- **New Track** starts the agent with `/track new <track>`: it asks for the goal
  and the limits of the track, and compares them with the other tracks. Choose the
  model the session starts with, from the ones the agent lists.
- **Tracks can start each other:** when you agree, a session runs
  `sessions.mjs start <track>`. The plugin sends `/track start <track>` to that
  track's Claude Code session, after its current turn, and notifies you. For the
  other agents it opens the session and copies the command.
- **One-click navigation & handoff:**
  - Double-click a track to focus its open tab or reopen the linked session.
  - **Switch Agent** automatically exports the recent conversation turns from
    the outgoing agent's local session log into `.agents/tracks/<slug>.context.md`,
    updates the track owner, closes the old tab, launches the target agent, with the
    model you choose, sends
    `/track take <track>`, and renames the tab back to the track title.
  - **Reload Session** sends `/track reload <track>`, which has the open session read
    its track and the rules again, for example after they changed. It only reads. A
    session does the same for others with `sessions.mjs reload --all --from <track>`.
  - **Link to Active Editor Tab** binds any track to the currently focused agent
    session tab.
- **Search, archive & customizable columns:** filter by name, owner, status,
  goal, branch, or `open`/`closed`/`archived`; toggle archived tracks; show/hide
  columns (persisted across restarts).
- **Local 1-click self-updater:** reads your configured custom `updatePlugins.xml`
  repository to install local builds directly from the toolbar.
- **Usage tab:** shows per-agent quota bars and reset countdowns (Antigravity via
  `agy usage`, Codex via local session logs, GitHub Copilot via `gh api`, and
  Claude rate-limit notices) with one-click **Open in Browser** links to each
  agent's official usage dashboard.

## Build and test

Requires JDK 21. To compile against a local IDE installation instead of
downloading one, create a gitignored `local.properties` file:

```properties
localIdePath=C:/Program Files/JetBrains/GoLand 2025.3
```

Then run:

```sh
./gradlew test buildPlugin
```

On Windows:

```powershell
.\gradlew.bat test buildPlugin
```

This produces `build/distributions/agent-tracks-<version>.zip` and
`build/distributions/updatePlugins.xml`.

## Install

In **Settings -> Plugins -> Gear icon -> Manage Plugin Repositories...**, add

```
https://github.com/seriallink/agent-tracks/releases/latest/download/updatePlugins.xml
```

then search for **Agent Tracks** in the Marketplace tab. New versions arrive as plugin
updates. To try a pre-release, or to install without the repository, download the zip
from [Releases](https://github.com/seriallink/agent-tracks/releases) and use **Install
Plugin from Disk...**.

To run local builds, add
`file:///path/to/agent-tracks/build/distributions/updatePlugins.xml` instead; the
**Update Plugin** button installs from there.

## Companion `/track` skill

This repository includes the companion `/track` skill in [`skill/track/`](skill/track/)
(`SKILL.md` and `sessions.mjs`), which teaches Claude Code, Codex, Antigravity,
and GitHub Copilot how to save, claim, and summarize `.agents/tracks/*.md`
files.

Each track has a stable `Scope` that you agree with the agent, and the script keeps
tracks from working on the same item:

```sh
sessions.mjs claim fixes graphql#12        # refused when another track holds it
sessions.mjs inbox vulns "..." --from fixes  # leave work to the track that owns it
sessions.mjs start vulns "..." --from fixes  # the same, and have it begin now
sessions.mjs now fixes "..."               # one line shown in the Now column
sessions.mjs wait fixes "Approve PR 12"    # up to you
sessions.mjs block fixes "Front: publish X" --on ui#7   # up to someone else
sessions.mjs check --remote                # conflicts, stale tracks, closed claims
```

The skill was called `/handoff`; [`skill/handoff/`](skill/handoff/) keeps the old
name working and can be linked next to it.

Install it globally so it is available in every project:

- **macOS / Linux:**
  ```sh
  mkdir -p ~/.agents/skills
  ln -s /path/to/agent-tracks/skill/track ~/.agents/skills/track
  ```
- **Windows (PowerShell):**
  ```powershell
  New-Item -ItemType Directory -Force "$HOME\.agents\skills" | Out-Null
  New-Item -ItemType Junction -Path "$HOME\.agents\skills\track" -Target "C:\path\to\agent-tracks\skill\track"
  ```

Agents forget to record that they wait for you. In Claude Code, two optional hooks
in `~/.claude/settings.json` remind them: after a reply that ends with a question,
and when you answer.

```json
"Stop": [{ "hooks": [{ "type": "command", "timeout": 10,
  "command": "node ~/.agents/skills/track/sessions.mjs hook stop" }] }],
"UserPromptSubmit": [{ "hooks": [{ "type": "command", "timeout": 10,
  "command": "node ~/.agents/skills/track/sessions.mjs hook prompt" }] }]
```

Requires Node.js 18+ for `sessions.mjs`. Add `.agents/tracks/` to your global
gitignore (`git config --global core.excludesFile`) so track files stay local.

## Release

Each version is published as a pre-release and promoted once it was tried in the IDE;
the update address offers only promoted versions.

```sh
scripts/release.sh publish notes.md   # the version in build.gradle.kts, from main
scripts/release.sh promote 1.2.3
scripts/release.sh check-skill        # publish runs it: the installed skill must match skill/
```

## License

[MIT](LICENSE)
