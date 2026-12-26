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
- **Live `Status` column:** shows `Pending` (orange, bold), `Working` (green),
  `Background` (green, commands or subagents still running after the turn),
  `Unread` (blue), `Idle`, and `Closed` by reading live tab state from Claude
  Code and JetBrains Air.
- **`Action` column:** what each track waits for you to decide or do, recorded
  by its session with `sessions.mjs wait`, or an approval pending in its tab.
- **`Now` and `Conflicts` columns:** show what each track is doing, and warn when
  two tracks claim the same issue, pull request or advisory, list the same
  worktree, or change the same file in different worktrees.
- **New Track** starts the agent with `/handoff new <track>`: it asks for the goal
  and the limits of the track, and compares them with the other tracks. Choose the
  model the session starts with, from the ones the agent lists.
- **Tracks can start each other:** when you agree, a session runs
  `sessions.mjs start <track>`. The plugin sends `/handoff start <track>` to that
  track's Claude Code session, after its current turn, and notifies you. For the
  other agents it opens the session and copies the command.
- **One-click navigation & handoff:**
  - Double-click a track to focus its open tab or reopen the linked session.
  - **Switch Agent** automatically exports the recent conversation turns from
    the outgoing agent's local session log into `.agents/tracks/<slug>.context.md`,
    updates the track owner, closes the old tab, launches the target agent, with the
    model you choose, sends
    `/handoff take <track>`, and renames the tab back to the track title.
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

1. **Settings -> Plugins -> Gear icon -> Install Plugin from Disk...** and
   select `build/distributions/agent-tracks-<version>.zip`.
2. Optional (for 1-click updates): **Settings -> Plugins -> Gear icon -> Manage
   Plugin Repositories...** and add
   `file:///path/to/agent-tracks/build/distributions/updatePlugins.xml`.

## Companion `/handoff` skill

This repository includes the companion `/handoff` skill in [`skill/handoff/`](skill/handoff/)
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
sessions.mjs wait fixes "Approve PR 12"    # shown in the Action column
sessions.mjs check --remote                # conflicts, stale tracks, closed claims
```

Install it globally so it is available in every project:

- **macOS / Linux:**
  ```sh
  mkdir -p ~/.agents/skills
  ln -s /path/to/agent-tracks/skill/handoff ~/.agents/skills/handoff
  ```
- **Windows (PowerShell):**
  ```powershell
  New-Item -ItemType Directory -Force "$HOME\.agents\skills" | Out-Null
  New-Item -ItemType Junction -Path "$HOME\.agents\skills\handoff" -Target "C:\path\to\agent-tracks\skill\handoff"
  ```

Agents forget to record that they wait for you. In Claude Code, two optional hooks
in `~/.claude/settings.json` remind them: after a reply that ends with a question,
and when you answer.

```json
"Stop": [{ "hooks": [{ "type": "command", "timeout": 10,
  "command": "node ~/.agents/skills/handoff/sessions.mjs hook stop" }] }],
"UserPromptSubmit": [{ "hooks": [{ "type": "command", "timeout": 10,
  "command": "node ~/.agents/skills/handoff/sessions.mjs hook prompt" }] }]
```

Requires Node.js 18+ for `sessions.mjs`. Add `.agents/tracks/` to your global
gitignore (`git config --global core.excludesFile`) so track files stay local.
