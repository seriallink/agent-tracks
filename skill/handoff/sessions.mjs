#!/usr/bin/env node
// Lists Claude Code and Codex sessions for a folder, prints a condensed
// transcript of one, and inspects shared handoff tracks in .agents/tracks/.
//
//   node sessions.mjs list [--agent claude|codex] [--scope <dir>] [--limit N] [--all]
//   node sessions.mjs show <title|id> [--agent claude|codex] [--scope <dir>]
//                          [--turns N] [--chars N]
//   node sessions.mjs tracks [--scope <dir>] [--json] [--all]
//
// The scope defaults to the parent of the main checkout, so the repositories
// next to it and every worktree, inside or beside a clone, are covered together.

import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { execFileSync } from "node:child_process";

const args = process.argv.slice(2);
const cmd = args[0];
const opt = (name, def) => {
  const i = args.indexOf(`--${name}`);
  return i >= 0 && i + 1 < args.length ? args[i + 1] : def;
};
const positional = args.slice(1).filter((a, i, all) => !a.startsWith("--") && !(i > 0 && all[i - 1].startsWith("--")));

const home = os.homedir();
const claudeHome = process.env.CLAUDE_CONFIG_DIR || path.join(home, ".claude");
const codexHome = process.env.CODEX_HOME || path.join(home, ".codex");

function defaultScope() {
  try {
    // The common dir is the main checkout's .git, also when run from a worktree.
    const common = execFileSync("git", ["rev-parse", "--path-format=absolute", "--git-common-dir"], { encoding: "utf8", stdio: ["ignore", "pipe", "ignore"] }).trim();
    return path.dirname(path.dirname(path.resolve(common)));
  } catch {
    return process.cwd();
  }
}
const scope = path.resolve(opt("scope", defaultScope()));
const norm = (p) => path.resolve(p).toLowerCase();
const inScope = (cwd) => !!cwd && (norm(cwd) + path.sep).startsWith(norm(scope) + path.sep);
const agentFilter = opt("agent", "");

function readJsonl(file) {
  const out = [];
  for (const line of fs.readFileSync(file, "utf8").split("\n")) {
    if (!line) continue;
    try { out.push(JSON.parse(line)); } catch { /* partial last line while the session writes */ }
  }
  return out;
}

function readHead(file, bytes) {
  const fd = fs.openSync(file, "r");
  try {
    const buf = Buffer.alloc(bytes);
    const n = fs.readSync(fd, buf, 0, bytes, 0);
    return buf.subarray(0, n).toString("utf8");
  } finally {
    fs.closeSync(fd);
  }
}

function readTail(file, bytes) {
  const size = fs.statSync(file).size;
  const fd = fs.openSync(file, "r");
  try {
    const start = Math.max(0, size - bytes);
    const buf = Buffer.alloc(size - start);
    fs.readSync(fd, buf, 0, buf.length, start);
    return buf.toString("utf8");
  } finally {
    fs.closeSync(fd);
  }
}

// Claude Code stores sessions in projects/<path with non-alphanumerics as "-">/.
function claudeSessions() {
  const root = path.join(claudeHome, "projects");
  if (!fs.existsSync(root)) return [];
  const prefix = scope.replace(/[^A-Za-z0-9]/g, "-").toLowerCase();
  const out = [];
  for (const dir of fs.readdirSync(root)) {
    if (!dir.toLowerCase().startsWith(prefix)) continue;
    for (const f of fs.readdirSync(path.join(root, dir))) {
      if (!f.endsWith(".jsonl")) continue;
      const file = path.join(root, dir, f);
      const st = fs.statSync(file);
      // Titles are appended as the session goes; the tail has the latest.
      const text = readTail(file, 4 << 20);
      const titles = [...text.matchAll(/"customTitle":"((?:[^"\\]|\\.)*)"/g)];
      const ai = [...text.matchAll(/"aiTitle":"((?:[^"\\]|\\.)*)"/g)];
      let title = titles.length ? JSON.parse(`"${titles.at(-1)[1]}"`) : "";
      if (!title && ai.length) title = JSON.parse(`"${ai.at(-1)[1]}"`);
      out.push({ agent: "claude", id: f.slice(0, -6), title, named: titles.length > 0, updated: st.mtime, size: st.size, file });
    }
  }
  return out;
}

function codexSessions() {
  const root = path.join(codexHome, "sessions");
  if (!fs.existsSync(root)) return [];
  const names = new Map();
  const idx = path.join(codexHome, "session_index.jsonl");
  if (fs.existsSync(idx)) for (const r of readJsonl(idx)) names.set(r.id, r.thread_name);
  const out = [];
  const walk = (d) => {
    for (const e of fs.readdirSync(d, { withFileTypes: true })) {
      const p = path.join(d, e.name);
      if (e.isDirectory()) walk(p);
      else if (e.name.startsWith("rollout-") && e.name.endsWith(".jsonl")) {
        const head = readHead(p, 1 << 20);
        // Subagent threads point at their parent; hide them unless --all.
        if (!args.includes("--all") && head.includes('"parent_thread_id":"')) continue;
        const m = head.match(/"cwd":"((?:[^"\\]|\\.)*)"/);
        const cwd = m ? JSON.parse(`"${m[1]}"`) : "";
        if (!inScope(cwd)) continue;
        const id = e.name.match(/([0-9a-f]{8}-[0-9a-f-]{27})\.jsonl$/)?.[1] ?? e.name;
        const st = fs.statSync(p);
        out.push({ agent: "codex", id, title: names.get(id) || "", named: names.has(id), updated: st.mtime, size: st.size, file: p, cwd });
      }
    }
  };
  walk(root);
  return out;
}

function allSessions() {
  const list = [];
  if (agentFilter !== "codex") list.push(...claudeSessions());
  if (agentFilter !== "claude") list.push(...codexSessions());
  return list.sort((a, b) => b.updated - a.updated);
}

const fmtTime = (d) => d.toISOString().slice(0, 16).replace("T", " ");
const clip = (s, n) => (s.length > n ? s.slice(0, n) + ` [... ${s.length - n} more chars]` : s);
const oneLine = (s, n) => clip(String(s).replace(/\s+/g, " ").trim(), n);

function list() {
  const limit = Number(opt("limit", "30"));
  console.log(`scope: ${scope} (times in UTC)`);
  for (const s of allSessions().slice(0, limit)) {
    const t = s.title ? (s.named ? s.title : `(auto) ${oneLine(s.title, 60)}`) : "(untitled)";
    console.log(`${s.agent.padEnd(6)}  ${fmtTime(s.updated)}  ${(s.size / 1e6).toFixed(1).padStart(6)} MB  ${s.id}  ${t}`);
  }
}

function pick(query) {
  const all = allSessions();
  const q = query.toLowerCase();
  const byId = all.filter((s) => s.id.toLowerCase().startsWith(q));
  if (byId.length === 1) return byId[0];
  const exact = all.filter((s) => s.title.toLowerCase() === q);
  if (exact.length === 1) return exact[0];
  const partial = exact.length ? exact : all.filter((s) => s.title.toLowerCase().includes(q));
  if (partial.length === 1) return partial[0];
  console.error(partial.length ? `"${query}" matches several sessions; pass --agent or an id:` : `no session matches "${query}" in ${scope}`);
  for (const s of partial) console.error(`  ${s.agent}  ${fmtTime(s.updated)}  ${s.id}  ${s.title}`);
  process.exit(2);
}

// A turn is one user message and everything the agent did until the next one.
function claudeTurns(file) {
  const recs = readJsonl(file).filter((r) => !r.isSidechain);
  const turns = [];
  const facts = { cwds: new Set(), branches: new Set(), prs: new Set() };
  let cur = null;
  for (const r of recs) {
    if (r.cwd) facts.cwds.add(r.cwd);
    if (cur && r.gitBranch && r.gitBranch !== "HEAD") cur.branch = r.gitBranch;
    if (cur && r.type === "pr-link" && r.prUrl) cur.prs = [...(cur.prs || []), r.prUrl];
    if (r.type === "user" && !r.isMeta) {
      const c = r.message?.content;
      const text = typeof c === "string" ? c : (c || []).filter((b) => b.type === "text").map((b) => b.text).join("\n");
      const isToolResult = Array.isArray(c) && c.some((b) => b.type === "tool_result");
      if (isToolResult || !text.trim()) continue;
      if (r.isCompactSummary) {
        turns.length = 0;
        cur = { time: r.timestamp, user: "[summary of the earlier conversation]\n" + text, events: [] };
        turns.push(cur);
        continue;
      }
      if (/^<(local-command|command-|system-reminder|task-notification)/.test(text.trim())) {
        if (cur && /^<command-name>/.test(text.trim())) cur.events.push(["cmd", oneLine(text.replace(/<[^>]+>/g, " "), 200)]);
        continue;
      }
      cur = { time: r.timestamp, user: text, events: [] };
      turns.push(cur);
    } else if (r.type === "assistant" && cur) {
      for (const b of r.message?.content || []) {
        if (b.type === "text" && b.text.trim()) cur.events.push(["say", b.text]);
        else if (b.type === "tool_use") cur.events.push(["tool", claudeTool(b)]);
      }
    }
  }
  return { turns, facts };
}

function claudeTool(b) {
  const i = b.input || {};
  switch (b.name) {
    case "Bash": return `Bash: ${oneLine(i.command || "", 300)}`;
    case "Edit": case "Write": case "NotebookEdit": return `${b.name}: ${i.file_path || i.notebook_path}`;
    case "Read": return `Read: ${i.file_path}`;
    case "Agent": return `Agent(${i.subagent_type || "general"}): ${oneLine(i.description || i.prompt || "", 150)}`;
    case "AskUserQuestion": return `AskUserQuestion: ${(i.questions || []).map((q) => oneLine(q.question, 200)).join(" | ")}`;
    case "Skill": return `Skill: ${i.skill} ${i.args || ""}`;
    default: return `${b.name}: ${oneLine(JSON.stringify(i), 150)}`;
  }
}

function codexTurns(file) {
  const recs = readJsonl(file);
  const turns = [];
  const facts = { cwds: new Set(), branches: new Set(), prs: new Set() };
  let cur = null;
  for (const r of recs) {
    const p = r.payload || {};
    if (r.type === "session_meta" && p.cwd) facts.cwds.add(p.cwd);
    if (r.type === "turn_context" && p.cwd) facts.cwds.add(p.cwd);
    if (r.type === "event_msg" && p.type === "item_completed" && p.item?.type === "UserMessage") {
      const text = (p.item.content || []).map((c) => c.text || "").join("\n");
      if (!text.trim()) continue;
      cur = { time: r.timestamp, user: text, events: [] };
      turns.push(cur);
    } else if (r.type === "event_msg" && p.type === "context_compacted") {
      if (cur) cur.events.push(["say", "[context compacted]"]);
    } else if (r.type === "response_item" && cur) {
      if (p.type === "message" && p.role === "assistant") {
        const text = (p.content || []).map((c) => c.text || "").join("\n");
        if (text.trim()) cur.events.push(["say", text]);
      } else if (p.type === "custom_tool_call" || p.type === "function_call" || p.type === "local_shell_call") {
        const input = String(p.input ?? p.arguments ?? JSON.stringify(p.action ?? ""));
        const files = [...input.matchAll(/\*\*\* (?:Update|Add|Delete) File: ([^\n\\]+)/g)].map((m) => m[1].trim());
        if (files.length) cur.events.push(["tool", `apply_patch: ${files.join(", ")}`]);
        else cur.events.push(["tool", `${p.name || p.type}: ${oneLine(input, 300)}`]);
      }
    }
  }
  return { turns, facts };
}

function show(query) {
  const s = pick(query);
  const turnsWanted = Number(opt("turns", "12"));
  const chars = Number(opt("chars", "1500"));
  const { turns, facts } = s.agent === "claude" ? claudeTurns(s.file) : codexTurns(s.file);
  const shown = turns.slice(-turnsWanted);
  // Facts come from the shown turns only, so that old work does not drown the current task.
  const text = shown.map((t) => t.user + "\n" + t.events.map((e) => e[1]).join("\n")).join("\n");
  const prs = new Set([...shown.flatMap((t) => t.prs || []), ...[...text.matchAll(/https:\/\/github\.com\/[\w.-]+\/[\w.-]+\/pull\/\d+/g)].map((m) => m[0])]);
  const branches = new Set(shown.map((t) => t.branch).filter(Boolean));
  const base = path.basename(scope).replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  const pathRe = new RegExp(`(?<![\\w/])[A-Za-z]:[\\\\/][^\\s"'\`)]*?${base}[\\\\/][\\w.-]+(?:[\\\\/]\\.worktrees[\\\\/][\\w.-]+)?|(?<![\\w/.])\\.worktrees[\\\\/][\\w.-]+`, "g");
  const paths = new Set([...text.matchAll(pathRe)].map((m) => m[0].replace(/\\/g, "/")));
  console.log(`# ${s.agent} session "${s.title || "(untitled)"}" ${s.id}`);
  console.log(`updated ${fmtTime(s.updated)} UTC; ${turns.length} turns since the last compaction; showing the last ${Math.min(turnsWanted, turns.length)}`);
  console.log(`file: ${s.file}`);
  if (Date.now() - s.updated < 15 * 60 * 1000) console.log("WARNING: updated in the last 15 minutes; the session may still be running.");
  console.log(`cwd: ${[...facts.cwds].join(", ")}`);
  if (branches.size) console.log(`session branch: ${[...branches].join(", ")}`);
  if (prs.size) console.log(`pull requests in these turns: ${[...prs].join(", ")}`);
  if (paths.size) console.log(`paths in these turns: ${[...paths].join(", ")}`);
  if (turns.length > shown.length && turns[0].user.startsWith("[summary")) {
    console.log(`\n## Summary from the last compaction\n${clip(turns[0].user, chars * 4)}`);
  }
  for (const t of shown) {
    console.log(`\n## [${String(t.time).slice(0, 16)}] USER\n${clip(t.user, chars * 2)}`);
    const says = t.events.filter((e) => e[0] === "say");
    const lastSay = says.at(-1);
    for (const e of t.events) {
      if (e[0] === "tool") console.log(`  - ${e[1]}`);
      else if (e[0] === "cmd") console.log(`  - /${e[1]}`);
      else console.log(`\n### AGENT\n${clip(e[1], e === lastSay ? chars * 3 : chars)}`);
    }
  }
}

function unquoteYaml(raw) {
  const s = raw.trim();
  if (!s) return "";
  if ((s.startsWith('"') && s.endsWith('"')) || (s.startsWith("'") && s.endsWith("'"))) {
    return s.slice(1, -1);
  }
  // Strip inline comments only outside quotes.
  return s.replace(/\s+#.*$/, "").trim();
}

function parseTrackFile(file, archived = false) {
  const raw = fs.readFileSync(file, "utf8").replace(/\r\n/g, "\n");
  const st = fs.statSync(file);
  const m = raw.match(/^---\n([\s\S]*?)\n---\n?([\s\S]*)$/);
  const fmText = m ? m[1] : "";
  const body = m ? m[2] : raw;
  const meta = {
    track: path.basename(file, ".md"),
    title: path.basename(file, ".md"),
    owner: "none",
    status: "idle",
    updated_at: st.mtime.toISOString(),
    session: { agent: "", title: "", id: "" },
    worktrees: [],
  };

  let section = null;
  let curItem = null;
  for (const line of fmText.split("\n")) {
    if (!line.trim() || /^\s*#/.test(line)) continue;
    const indent = line.match(/^(\s*)/)[1].length;
    if (indent === 0) {
      curItem = null;
      const kv = line.match(/^([\w-]+):\s*(.*)$/);
      if (!kv) continue;
      const [, key, val] = kv;
      const clean = unquoteYaml(val);
      if (key === "session" && !clean) {
        section = "session";
      } else if (key === "worktrees" && (!clean || clean === "[]")) {
        section = "worktrees";
      } else {
        section = null;
        if (clean) meta[key] = clean;
      }
    } else if (section === "session") {
      const kv = line.trim().match(/^([\w-]+):\s*(.*)$/);
      if (kv) meta.session[kv[1]] = unquoteYaml(kv[2]);
    } else if (section === "worktrees") {
      const itemMatch = line.trim().match(/^-\s*([\w-]+):\s*(.*)$/);
      if (itemMatch) {
        curItem = { path: "", branch: "", pr: "" };
        curItem[itemMatch[1]] = unquoteYaml(itemMatch[2]);
        meta.worktrees.push(curItem);
      } else if (curItem) {
        const kv = line.trim().match(/^([\w-]+):\s*(.*)$/);
        if (kv) curItem[kv[1]] = unquoteYaml(kv[2]);
      }
    }
  }

  const goalMatch = body.match(/^##\s+Goal\s*\n+([^\n#][^\n]*)/m);
  const goal = goalMatch ? goalMatch[1].trim() : "";

  const worktrees = meta.worktrees.map((wt) => {
    const wtPath = wt.path ? wt.path.replace(/\\/g, "/") : "";
    const exists = !!wtPath && fs.existsSync(wtPath);
    let dirty = false;
    let currentBranch = wt.branch || "";
    if (exists) {
      try {
        const porcelain = execFileSync("git", ["-C", wtPath, "status", "--porcelain"], { encoding: "utf8", stdio: ["ignore", "pipe", "ignore"] });
        dirty = porcelain.trim().length > 0;
        const br = execFileSync("git", ["-C", wtPath, "branch", "--show-current"], { encoding: "utf8", stdio: ["ignore", "pipe", "ignore"] }).trim();
        if (br) currentBranch = br;
      } catch { /* ignore non-git paths */ }
    }
    return {
      path: wtPath,
      branch: currentBranch,
      pr: wt.pr ? (Number.isNaN(Number(wt.pr)) ? wt.pr : Number(wt.pr)) : null,
      exists,
      dirty,
    };
  });

  return {
    track: meta.track,
    title: meta.title,
    owner: meta.owner,
    status: meta.status,
    updated_at: meta.updated_at,
    file: file.replace(/\\/g, "/"),
    archived,
    session: meta.session,
    worktrees,
    goal,
  };
}

function discoverWorktrees() {
  const found = [];
  const seen = new Set();
  if (!fs.existsSync(scope)) return found;
  for (const e of fs.readdirSync(scope, { withFileTypes: true })) {
    if (!e.isDirectory() || e.name.startsWith(".")) continue;
    const repo = path.join(scope, e.name);
    const gitPath = path.join(repo, ".git");
    if (!fs.existsSync(gitPath) || !fs.statSync(gitPath).isDirectory()) continue;
    try {
      const out = execFileSync("git", ["-C", repo, "worktree", "list", "--porcelain"], { encoding: "utf8", stdio: ["ignore", "pipe", "ignore"] });
      let cur = null;
      const pushCur = () => {
        if (!cur) return;
        const key = norm(cur.path);
        if (key !== norm(repo) && !seen.has(key)) {
          seen.add(key);
          found.push(cur);
        }
      };
      for (const line of out.split(/\r?\n/)) {
        if (line.startsWith("worktree ")) {
          pushCur();
          cur = { repo: e.name, path: line.slice(9).trim().replace(/\\/g, "/"), branch: "" };
        } else if (cur && line.startsWith("branch refs/heads/")) {
          cur.branch = line.slice(18).trim();
        }
      }
      pushCur();
    } catch { /* ignore */ }
  }
  return found;
}

function resolveTracksDir() {
  try {
    const top = execFileSync("git", ["rev-parse", "--show-toplevel"], { encoding: "utf8", stdio: ["ignore", "pipe", "ignore"] }).trim();
    if (top) {
      const direct = path.join(top, ".agents", "tracks");
      if (fs.existsSync(direct)) return direct;
      const parentTracks = path.join(path.dirname(top), ".agents", "tracks");
      if (fs.existsSync(parentTracks)) return parentTracks;
      return direct;
    }
  } catch { /* fall back to scope */ }
  return path.join(scope, ".agents", "tracks");
}

function tracks() {
  const tracksDir = resolveTracksDir();
  const list = [];
  const loadDir = (dir, archived) => {
    if (!fs.existsSync(dir)) return;
    for (const f of fs.readdirSync(dir)) {
      if (!f.endsWith(".md") || f.toLowerCase() === "readme.md" || f.toLowerCase().endsWith(".context.md")) continue;
      list.push(parseTrackFile(path.join(dir, f), archived));
    }
  };
  loadDir(tracksDir, false);
  if (args.includes("--all")) loadDir(path.join(tracksDir, "archive"), true);
  list.sort((a, b) => String(b.updated_at).localeCompare(String(a.updated_at)));

  const claimed = new Set(list.flatMap((t) => t.worktrees.map((w) => norm(w.path))));
  const untrackedWorktrees = discoverWorktrees().filter((w) => !claimed.has(norm(w.path)));

  if (args.includes("--json")) {
    console.log(JSON.stringify({
      scope: scope.replace(/\\/g, "/"),
      tracksDir: tracksDir.replace(/\\/g, "/"),
      tracks: list,
      untrackedWorktrees,
    }, null, 2));
    return;
  }

  console.log(`tracks: ${tracksDir.replace(/\\/g, "/")}`);
  if (!list.length) {
    console.log("  (no track files yet)");
  } else {
    console.log(`${"TRACK".padEnd(14)}  ${"OWNER".padEnd(11)}  ${"STATUS".padEnd(12)}  ${"UPDATED".padEnd(16)}  ${"WT".padEnd(2)}  GOAL`);
    for (const t of list) {
      const upd = String(t.updated_at).slice(0, 16).replace("T", " ");
      const label = t.archived ? `${t.track} (arch)` : t.track;
      console.log(`${label.padEnd(14)}  ${t.owner.padEnd(11)}  ${t.status.padEnd(12)}  ${upd.padEnd(16)}  ${String(t.worktrees.length).padEnd(2)}  ${oneLine(t.goal || t.title, 60)}`);
    }
  }
  if (untrackedWorktrees.length) {
    console.log("\nuntracked worktrees:");
    for (const w of untrackedWorktrees) {
      console.log(`  ${w.path}  (${w.branch || "detached"})`);
    }
  }
}

if (cmd === "list") list();
else if (cmd === "show" && positional[0]) show(positional.join(" "));
else if (cmd === "tracks") tracks();
else {
  console.error("usage: sessions.mjs list [--agent claude|codex] [--scope dir] [--limit N] [--all]\n       sessions.mjs show <title|id> [--agent claude|codex] [--scope dir] [--turns N] [--chars N]\n       sessions.mjs tracks [--scope dir] [--json] [--all]");
  process.exit(1);
}
