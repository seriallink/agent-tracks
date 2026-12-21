---
name: handoff
description: Save, claim or inspect shared work tracks across Claude Code, Codex, Antigravity and GitHub Copilot in any project. Also reads Claude Code and Codex session transcripts by title or ID.
---

# Handoff between agent sessions

Work is organized into **tracks** under `<tracksDir>/<slug>.md` (for example
`features.md`, `fixes.md`, `docs.md`, `improvs.md`, `tests.md`, `vulns.md`).

## Resolving `<tracksDir>`

Use the same rule as the GoLand **Agent Tracks** plugin so it works in both
single-repo projects and multi-repo workspaces:

1. Check `<repoRoot>/.agents/tracks` â€” use it if it exists.
2. Else check `<repoRoot>/../.agents/tracks` (or `<repoRoot>/../.agents`) â€” use
   `<repoRoot>/../.agents/tracks` if it exists (multi-repo workspace).
3. Otherwise create and use `<repoRoot>/.agents/tracks`.

If a shared `<tracksDir>/../memory/MEMORY.md` file exists next to `<tracksDir>`,
read it when resuming a track.

Each track file is the single source of truth for **who currently owns the
track** (`claude`, `codex`, `antigravity`, `copilot`, or `none`) and what state
it is in. Keep only one active tab per track: save the track when leaving an
agent, close or park that tab, and claim the track in the next agent.

The helper script `sessions.mjs` sits next to this file
(`~/.agents/skills/handoff/sessions.mjs`):

```sh
node ~/.agents/skills/handoff/sessions.mjs tracks [--json] [--all]
node ~/.agents/skills/handoff/sessions.mjs list
node ~/.agents/skills/handoff/sessions.mjs show "<title or id>" [--agent claude|codex] [--turns 12] [--chars 1500]
```

- `tracks` lists every track in `<tracksDir>` with its owner, status, last
  update, worktree count, goal preview and any untracked worktrees (`--json`
  for IDE tooling; `--all` includes `archive/`).
- `list` shows Claude Code and Codex sessions for the current repository/folder
  and its worktrees, newest first. `--all` includes subagent threads.
- `show` prints the last turns since the last compaction from a Claude Code or
  Codex transcript. A title shared by both agents needs `--agent` or an id
  prefix. The script only reads; it never changes a transcript.

## Track frontmatter schema

```yaml
---
track: features
title: Features
owner: claude          # claude | codex | antigravity | copilot | none
status: active         # active | waiting-user | blocked | idle
updated_at: 2026-12-20T13:30:00-03:00
session:
  agent: claude
  title: Features
  id: ""
  url: ""
worktrees:
  - path: /absolute/path/to/.worktrees/example
    branch: feat/example
    pr: 123
---
```

Keep frontmatter keys in this simple YAML subset (scalars, one-level maps,
lists of simple maps) so lightweight parsers and the GoLand plugin can read it.

## Commands / Intents

Normalize the track name to a lowercase kebab-case `<slug>` (for example
`"Features"` -> `features`).

### 1. List tracks (`/handoff` or `/handoff list`)

Run `sessions.mjs tracks` and show the user the current tracks, who owns each
one, and any untracked worktrees.

### 2. Save a track (`/handoff save <track>`, or saving before switching agents)

Create or update `<tracksDir>/<slug>.md`:

1. Set the YAML frontmatter:
   - `track`: `<slug>`
   - `title`: human title (e.g. `Features`)
   - `owner`: your agent id (`claude`, `codex`, `antigravity`, or `copilot`), or
     `none` if you are releasing the track without a next owner yet
   - `status`: `active`, `waiting-user`, `blocked`, or `idle`
   - `updated_at`: current ISO-8601 timestamp with local offset
   - `session`: `agent`, `title` (if known), `id` (if known), preserve `url` and
     `air_id` if present
   - `worktrees`: list of `{ path, branch, pr }` owned by this track (omit `pr`
     or leave empty when none exists)
2. Write or refresh the body sections:
   - `## Goal` â€” what this track is working on, in the user's terms.
   - `## Done and verified` â€” completed and tested work.
   - `## Next` â€” ordered remaining steps.
   - `## Pending decisions` â€” choices waiting for the user, with options
     already presented.
   - `## Do not repeat` â€” comments already posted, issues already created, or
     actions not to redo.
3. Reply with the track path and the ready-to-paste resume command for the next
   agent: `/handoff take <slug>`.

### 3. Claim / resume a track (`/handoff take <track>` or `/handoff <track>`)

1. Read `<tracksDir>/<slug>.md` (and `<tracksDir>/<slug>.context.md` if it
   exists — it contains recent real conversation turns automatically exported
   from the outgoing agent's session log by Agent Tracks — plus
   `<tracksDir>/../memory/MEMORY.md` if it exists and is not already loaded).
   If no track file exists yet, run `sessions.mjs tracks` to see available
   tracks or ask the user.
2. Check if the previous owner may still be active:
   - If `owner` is a different agent and `updated_at` is within the last 15
     minutes, or `sessions.mjs show` warns the outgoing session was updated in
     the last 15 minutes, ask the user before writing to the track's worktrees.
3. If the previous owner was Claude Code or Codex and you need detail beyond
   the track file, run `sessions.mjs show` (start with `--turns 12`).
4. Check the real repository state before continuing:
   - `git worktree list`
   - `git -C <worktree> status --short` and
     `git -C <worktree> log --oneline origin/master..` (or the repo's default
     branch) for each track worktree
   - `gh pr view <n> --json state,statusCheckRollup,reviewDecision` for each PR
5. Update the track file frontmatter: set `owner` to your own agent id,
   `session.agent` to your id, `status: active`, and refresh `updated_at`.
   Preserve `session.url` and `session.air_id` if already present (do not clear
   them to `""`). **Never overwrite or shorten existing body content** in the
   track file during `take` — keep all existing notes intact; only populate the
   body sections if they are empty or still have placeholder/import text.
6. Reply with a **full inline handoff summary** in the user's language
   (matching the track file or previous session, e.g. Portuguese if they are in
   Portuguese). **NEVER** reply with a meta one-liner like "Claimed the track
   and updated it with goal, next steps, and decisions" — the user must be able
   to read the actual state directly in your reply without opening the `.md`
   file. Always render these sections inline:
   - **Track & Owner:** track name, previous owner -> new owner, and whether
     context came from a recent `/handoff save` or was recovered from
     `sessions.mjs show` / `MEMORY.md` / git state.
   - **Goal:** actual goal of the track.
   - **Repo / Worktrees / PRs:** each active worktree (path, branch, dirty vs.
     clean status) and open PR (number, state, CI/review status), or current
     branch/HEAD if no worktrees exist.
   - **Done and verified:** concrete completed items (PRs, issues, findings,
     tables/lists from the previous session that still matter).
   - **Next:** ordered concrete next steps ready to execute.
   - **Pending decisions / Do not repeat:** any open choices, blockers, or
     actions not to redo.
   Take over the track and its worktrees, including cleanup after merge, and
   ask the user how they want to proceed if the next step is not already clear.

### 4. Finish / archive a track

When a track's work is completely done and its worktrees are cleaned up, either:
- set `owner: none`, `status: idle`, `worktrees: []` if it is a standing track;
  or
- move the file to `<tracksDir>/archive/<slug>-<YYYY-MM-DD>.md` if it was a
  one-off track.
