#!/usr/bin/env node
// Lists Claude Code and Codex sessions for a folder, prints a condensed
// transcript of one, and inspects shared work tracks in .agents/tracks/.
//
//   node sessions.mjs list [--agent claude|codex] [--scope <dir>] [--limit N] [--all]
//   node sessions.mjs show <title|id> [--agent claude|codex] [--scope <dir>]
//                          [--turns N] [--chars N]
//   node sessions.mjs tracks [--scope <dir>] [--json] [--all]
//   node sessions.mjs claim|release <track> <ref...>
//   node sessions.mjs now <track> "<text>"
//   node sessions.mjs wait <track> "<what the user has to do or decide>"   ("" when answered)
//   node sessions.mjs block <track> "<who: what>" [--on <ref>]          ("" when unblocked)
//   node sessions.mjs hook stop|prompt   (Claude Code hooks; input on stdin)
//   node sessions.mjs inbox <track> "<text>" --from <track>
//   node sessions.mjs start <track> "<text>" --from <track>
//   node sessions.mjs reload <track...>|--all --from <track>
//   node sessions.mjs accept <track>
//   node sessions.mjs check [--remote] [--json]
//   node sessions.mjs overview [<track>...] [--remote]
//
// The scope defaults to the parent of the main checkout, so the repositories
// next to it and every worktree, inside or beside a clone, are covered together.

import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { execFile, execFileSync } from "node:child_process";

const args = process.argv.slice(2);
const cmd = args[0];
const opt = (name, def) => {
  const i = args.indexOf(`--${name}`);
  return i >= 0 && i + 1 < args.length ? args[i + 1] : def;
};
const switches = new Set(["--json", "--all", "--remote"]);
const positional = args.slice(1).filter((a, i, all) => !a.startsWith("--") && !(i > 0 && all[i - 1].startsWith("--") && !switches.has(all[i - 1])));

const home = os.homedir();
const claudeHome = process.env.CLAUDE_CONFIG_DIR || path.join(home, ".claude");
const codexHome = process.env.CODEX_HOME || path.join(home, ".codex");

function defaultScope() {
  try {
    // The common dir is the main checkout's .git, also when run from a worktree.
    const common = execFileSync("git", ["rev-parse", "--path-format=absolute", "--git-common-dir"], { encoding: "utf8", stdio: ["ignore", "pipe", "ignore"] }).trim();
    return path.dirname(path.dirname(path.resolve(common)));
  } catch {
    // Outside a clone, the workspace is the folder that holds .agents.
    for (let dir = process.cwd(); path.dirname(dir) !== dir; dir = path.dirname(dir)) {
      if (fs.existsSync(path.join(dir, ".agents", "tracks"))) return dir;
    }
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

  const scopeText = sectionText(body, "Scope");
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
    now: meta.now || "",
    waiting: meta.waiting || "",
    blocked: meta.blocked || "",
    blockedOn: meta.blocked_on || "",
    blockedDays: Math.max(0, Math.floor((Date.now() - (Date.parse(meta.blocked_since) || Date.now())) / 864e5)),
    claims: splitClaims(meta.claims),
    scope: scopeText,
  };
}

const splitClaims = (s) => String(s || "").split(",").map((c) => c.trim()).filter(Boolean);

function sectionText(body, name) {
  const lines = body.split("\n");
  const start = lines.findIndex((l) => new RegExp(`^##\\s+${name}\\s*$`).test(l));
  if (start < 0) return "";
  const rest = lines.slice(start + 1);
  const end = rest.findIndex((l) => /^##\s/.test(l));
  return (end < 0 ? rest : rest.slice(0, end)).join("\n").trim();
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
  // Outside a clone, such as in the workspace folder or below its .agents, look upwards.
  for (let dir = process.cwd(); ; dir = path.dirname(dir)) {
    const candidate = path.join(dir, ".agents", "tracks");
    if (fs.existsSync(candidate)) return candidate;
    if (path.dirname(dir) === dir) break;
  }
  return path.join(scope, ".agents", "tracks");
}

function fail(message, code = 1) {
  console.error(message);
  process.exit(code);
}

const git = (dir, ...a) => execFileSync("git", ["-C", dir, ...a], { encoding: "utf8", stdio: ["ignore", "pipe", "ignore"] }).trim();

function currentRepo() {
  try {
    return path.basename(path.dirname(git(".", "rev-parse", "--path-format=absolute", "--git-common-dir")));
  } catch {
    return "";
  }
}

// Claims are compared as text, so every spelling of a reference maps to one form:
// repo#123, GHSA-xxxx-xxxx-xxxx or CVE-2026-1234.
function normalizeRef(raw) {
  const s = raw.trim();
  let m = s.match(/GHSA(-[0-9a-z]{4}){3}/i);
  if (m) return `GHSA${m[0].slice(4).toLowerCase()}`;
  m = s.match(/CVE-\d{4}-\d+/i);
  if (m) return m[0].toUpperCase();
  m = s.match(/github\.com\/[\w.-]+\/([\w.-]+)\/(?:issues|pull)\/(\d+)/i) || s.match(/^(?:[\w.-]+\/)?([\w.-]+)#(\d+)$/);
  if (m) return `${m[1].toLowerCase()}#${m[2]}`;
  m = s.match(/^#?(\d+)$/);
  if (m) {
    const repo = currentRepo();
    if (!repo) fail(`"${raw}" needs a repository, such as graphql#${m[1]}, outside a clone`);
    return `${repo.toLowerCase()}#${m[1]}`;
  }
  return fail(`"${raw}" is not an issue, pull request, GHSA or CVE reference`);
}

function trackFiles(tracksDir) {
  if (!fs.existsSync(tracksDir)) return [];
  return fs.readdirSync(tracksDir)
    .filter((f) => f.endsWith(".md") && f.toLowerCase() !== "readme.md" && !f.toLowerCase().endsWith(".context.md"))
    .map((f) => path.join(tracksDir, f));
}

// Two agents may claim at the same moment; mkdir is atomic, so only one checks and writes at a time.
function withLock(tracksDir, fn) {
  if (!fs.existsSync(tracksDir)) fail(`no tracks here: ${tracksDir} does not exist; run this from the project`);
  const lock = path.join(tracksDir, ".lock");
  const deadline = Date.now() + 5000;
  for (;;) {
    try {
      fs.mkdirSync(lock);
      break;
    } catch (err) {
      if (err.code !== "EEXIST" && err.code !== "EPERM") throw err;
      if (Date.now() > deadline) fail(`${lock} is held; remove it if no other agent is writing a track`);
      Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, 50);
    }
  }
  // fn may end the process, which skips finally but not the exit handler.
  const unlock = () => fs.rmSync(lock, { recursive: true, force: true });
  process.on("exit", unlock);
  try {
    return fn();
  } finally {
    process.off("exit", unlock);
    unlock();
  }
}

function editTrack(slug, edit) {
  const file = path.join(resolveTracksDir(), `${slug}.md`);
  if (!fs.existsSync(file)) fail(`no track "${slug}" in ${path.dirname(file)}`);
  const raw = fs.readFileSync(file, "utf8");
  const eol = raw.includes("\r\n") ? "\r\n" : "\n";
  const m = raw.replace(/\r\n/g, "\n").match(/^---\n([\s\S]*?)\n---\n?([\s\S]*)$/);
  if (!m) fail(`${file} has no frontmatter`);
  const { fm, body } = edit({ fm: m[1], body: m[2] });
  fs.writeFileSync(file, `---\n${fm}\n---\n${body}`.replace(/\n/g, eol));
}

function setKey(fm, key, value) {
  const lines = fm.split("\n");
  const at = lines.findIndex((l) => l.startsWith(`${key}:`));
  if (at >= 0) lines[at] = `${key}: ${value}`;
  else lines.splice(lines.findIndex((l) => l.startsWith("updated_at:")) + 1 || lines.length, 0, `${key}: ${value}`);
  return lines.join("\n");
}

const quoted = (s) => `"${s.replace(/\s+/g, " ").trim().replace(/"/g, "'")}"`;

function localIso(d = new Date()) {
  const off = -d.getTimezoneOffset();
  const two = (n) => String(Math.trunc(Math.abs(n))).padStart(2, "0");
  const local = new Date(d.getTime() + off * 60000).toISOString().slice(0, 19);
  return `${local}${off < 0 ? "-" : "+"}${two(off / 60)}:${two(off % 60)}`;
}

function claim(slug, refs) {
  const wanted = refs.map(normalizeRef);
  const tracksDir = resolveTracksDir();
  withLock(tracksDir, () => {
    const all = trackFiles(tracksDir).map((f) => parseTrackFile(f));
    const taken = wanted.flatMap((ref) => all.filter((t) => t.track !== slug && t.claims.includes(ref)).map((t) => [ref, t]));
    if (taken.length) {
      for (const [ref, t] of taken) console.error(`${ref} belongs to track "${t.track}" (owner ${t.owner}${t.now ? `, now: ${t.now}` : ""})`);
      fail(`nothing claimed; tell the user, or leave it there: inbox ${taken[0][1].track} "<text>" --from ${slug}`, 3);
    }
    editTrack(slug, ({ fm, body }) => {
      const own = all.find((t) => t.track === slug)?.claims || [];
      const next = [...new Set([...own, ...wanted])].join(", ");
      return { fm: setKey(setKey(fm, "claims", quoted(next)), "updated_at", localIso()), body };
    });
    console.log(`${slug} claimed ${wanted.join(", ")}`);
  });
}

function release(slug, refs) {
  const gone = new Set(refs.map(normalizeRef));
  const tracksDir = resolveTracksDir();
  withLock(tracksDir, () => {
    const file = path.join(tracksDir, `${slug}.md`);
    if (!fs.existsSync(file)) fail(`no track "${slug}" in ${tracksDir}`);
    const own = parseTrackFile(file).claims;
    const next = own.filter((c) => !gone.has(c));
    editTrack(slug, ({ fm, body }) => ({ fm: setKey(setKey(fm, "claims", quoted(next.join(", "))), "updated_at", localIso()), body }));
    console.log(`${slug} released ${own.filter((c) => gone.has(c)).join(", ") || "nothing"}`);
  });
}

function setNow(slug, text) {
  withLock(resolveTracksDir(), () => {
    editTrack(slug, ({ fm, body }) => ({ fm: setKey(setKey(fm, "now", quoted(text)), "updated_at", localIso()), body }));
    console.log(`${slug} now: ${text || "(empty)"}`);
  });
}

// What the user has to answer or do before the track can go on. The status follows it.
function setWaiting(slug, text) {
  withLock(resolveTracksDir(), () => {
    editTrack(slug, ({ fm, body }) => {
      return { fm: setKey(withStatus(setKey(fm, "waiting", quoted(text))), "updated_at", localIso()), body };
    });
    console.log(text ? `${slug} waits for the user: ${text}` : `${slug} no longer waits for the user`);
  });
}

// What the user can do comes first, then what others hold up; without either, those two statuses end.
function withStatus(fm) {
  const has = (key) => new RegExp(`^${key}:\\s*"[^"]`, "m").test(fm);
  if (has("waiting")) return setKey(fm, "status", "waiting-user");
  if (has("blocked")) return setKey(fm, "status", "blocked");
  return /^status:\s*(waiting-user|blocked)/m.test(fm) ? setKey(fm, "status", "active") : fm;
}

// Someone other than the user, or other work, holds the whole track up. With --on, check --remote reports when
// that issue or pull request closes.
function setBlocked(slug, text) {
  const on = text && opt("on", "") ? normalizeRef(opt("on", "")) : "";
  withLock(resolveTracksDir(), () => {
    editTrack(slug, ({ fm, body }) => {
      const same = fm.split("\n").includes(`blocked: ${quoted(text)}`);
      let next = setKey(setKey(fm, "blocked_on", quoted(on)), "blocked", quoted(text));
      if (!same || !text) next = setKey(next, "blocked_since", text ? localIso() : '""');
      return { fm: setKey(withStatus(next), "updated_at", localIso()), body };
    });
    console.log(text ? `${slug} is blocked: ${text}${on ? ` (${on})` : ""}` : `${slug} is no longer blocked`);
  });
}

const blockedText = (t) => `${t.blocked}${t.blockedOn ? ` (${t.blockedOn})` : ""}, for ${t.blockedDays} days`;

// Whether a reply leaves something for the user, judged by its end, where the question or request is.
function asksUser(message) {
  const end = message.replace(/```[\s\S]*?```/g, " ").replace(/`[^`]*`/g, " ").replace(/https?:\/\/\S+/g, " ").trim().slice(-1500);
  return /\?(?=[\s*_)"'”]|$)/.test(end)
    || /(falta(m)? voc[êe]|depende(m)? de voc[êe]|esper\w+ (por |a sua |o seu |sua |seu )?(voc[êe]|resposta|decis|aprova|ok\b)|waiting (for|on) you|your (approval|decision|answer|go-ahead))/i.test(end);
}

// The hooks run for every Claude Code session, so anything unexpected must let the session go on.
async function hook(event) {
  let input = "";
  for await (const chunk of process.stdin) input += chunk;
  const { cwd, transcript_path: transcript, stop_hook_active: again, last_assistant_message: message } = JSON.parse(input);
  if (event === "stop" && (again || !message || !asksUser(message))) return;
  if (cwd) process.chdir(cwd);
  const titles = [...readTail(transcript, 1 << 20).matchAll(/"customTitle":"((?:[^"\\]|\\.)*)"/g)];
  if (!titles.length) return;
  const title = JSON.parse(`"${titles.at(-1)[1]}"`).toLowerCase();
  const track = trackFiles(resolveTracksDir()).map((f) => parseTrackFile(f)).find((t) => t.owner === "claude" && t.title.toLowerCase() === title);
  if (!track) return;
  const script = `node "${process.argv[1].replace(/\\/g, "/")}"`;
  const command = `${script} wait ${track.track}`;
  if (event === "prompt" && track.blocked) {
    console.log(`The track "${track.track}" is marked as blocked: "${track.blocked}". If this message says it is unblocked, run: ${script} block ${track.track} ""`);
  }
  if (event === "prompt" && track.waiting) {
    console.log(`The track "${track.track}" is marked as waiting for the user: "${track.waiting}". If this message settles it, run: ${command} "" (or with what still waits).`);
  } else if (event === "stop" && !track.waiting) {
    const reason = `Your reply seems to leave something for the user. If the track "${track.track}" cannot go on without their answer or action, run: ${command} "<one line, in the user's language: what they have to decide or do>". An optional offer or a rhetorical question does not count. Either way, end without repeating your reply.`;
    console.log(JSON.stringify({ decision: "block", reason }));
  }
}

// Leaves updated_at alone: the receiving track's owner did not write this.
function inbox(slug, text) {
  const from = opt("from", "");
  if (!from) fail("inbox needs --from <track>");
  withLock(resolveTracksDir(), () => {
    editTrack(slug, ({ fm, body }) => {
      const entry = `- [ ] ${localIso().slice(0, 10)}, from ${from}: ${text.replace(/\s+/g, " ").trim()}`;
      const lines = body.split("\n");
      let head = lines.findIndex((l) => /^##\s+Inbox\s*$/.test(l));
      if (head < 0) {
        const done = lines.findIndex((l) => /^##\s+Done and verified\s*$/.test(l));
        head = done < 0 ? lines.length : done;
        lines.splice(head, 0, "## Inbox", "", "");
      }
      let end = lines.findIndex((l, i) => i > head && /^##\s/.test(l));
      if (end < 0) end = lines.length;
      const items = lines.slice(head + 1, end).filter((l) => l.trim() && !/^-\s*(None\.?)?\s*$/.test(l));
      lines.splice(head + 1, end - head - 1, "", ...items, entry, "");
      return { fm, body: lines.join("\n") };
    });
    console.log(`left in the inbox of ${slug}`);
  });
}

// Branches may start from dev while the default branch is main, so compare with the nearest one.
function baseBranch(dir) {
  let best = null;
  for (const base of ["origin/HEAD", "origin/dev", "origin/develop", "origin/master", "origin/main"]) {
    try {
      const ahead = Number(git(dir, "rev-list", "--count", `${base}..HEAD`));
      if (!best || ahead < best.ahead) best = { base, ahead };
    } catch { /* no such branch */ }
  }
  return best?.base;
}

const openInbox = (body) => sectionText(body.replace(/\r\n/g, "\n"), "Inbox").split("\n").filter((l) => /^-\s*\[ \]/.test(l));
const requestsDir = () => path.join(resolveTracksDir(), ".requests");
const sleep = (ms) => new Promise((ok) => setTimeout(ok, ms));

// Leaves the work in the inbox and rings: the Agent Tracks plugin sends "/track start" to the track, which
// deletes the request with "accept". The outcome is worth waiting for, since the user asked for it now.
async function start(slug, text) {
  const from = opt("from", "");
  if (!from) fail("start needs --from <track>");
  if (from === slug) fail("a track does not start itself");
  const file = path.join(resolveTracksDir(), `${slug}.md`);
  if (!fs.existsSync(file)) fail(`no track "${slug}" in ${resolveTracksDir()}`);
  const { owner } = parseTrackFile(file);
  inbox(slug, text);
  if (owner === "none") fail(`"${slug}" has no agent, so nothing can start it; the request stays in its inbox`, 3);

  const request = ring(slug, from, "start", text.replace(/\s+/g, " ").trim());
  const seconds = Number(opt("wait", "60"));
  let status = "pending";
  for (const end = Date.now() + seconds * 1000; Date.now() < end; await sleep(500)) {
    if (!fs.existsSync(request)) return console.log(`${slug} accepted and is starting`);
    status = statusOf(request) || status;
    if (status === "sent" && owner !== "claude") break;
  }
  if (status === "sent" && owner !== "claude") console.log(`the IDE opened ${slug} (${owner}) and copied the command; the user has to paste it there`);
  else if (status === "pending") console.log(`not started yet: ${slug} is busy, or the IDE is closed. It starts when the current turn ends; after 10 minutes the IDE asks the user first`);
  else console.log(`sent to ${slug}, which has not accepted yet; the IDE tells the user if it does not`);
}

function ring(slug, from, kind, text) {
  const dir = requestsDir();
  fs.mkdirSync(dir, { recursive: true });
  const request = path.join(dir, `${Date.now()}-${slug}.json`);
  fs.writeFileSync(`${request}.tmp`, JSON.stringify({ track: slug, from, kind, text, created_at: localIso(), status: "pending" }));
  fs.renameSync(`${request}.tmp`, request);
  return request;
}

// Has the open sessions of other tracks read the rules again. Leaves nothing in their inbox: there is no work in it.
async function reload(slugs) {
  const from = opt("from", "");
  if (!from) fail("reload needs --from <track>");
  const list = trackFiles(resolveTracksDir()).map((f) => parseTrackFile(f));
  const unknown = slugs.filter((slug) => !list.some((t) => t.track === slug));
  if (unknown.length) fail(`no track ${unknown.join(", ")}`);
  const targets = list.filter((t) => t.track !== from && (args.includes("--all") ? t.owner !== "none" : slugs.includes(t.track)));
  if (!targets.length) fail("name the tracks to reload, or pass --all");

  const claude = targets.filter((t) => t.owner === "claude");
  const open = new Map(claude.map((t) => [t.track, ring(t.track, from, "reload", "reload only")]));
  const done = [];
  const closed = [];
  for (const end = Date.now() + Number(opt("wait", "90")) * 1000; open.size && Date.now() < end; await sleep(500)) {
    for (const [slug, file] of open) {
      if (!fs.existsSync(file)) done.push(slug);
      else if (statusOf(file) === "closed") {
        fs.rmSync(file, { force: true });
        closed.push(slug);
      } else continue;
      open.delete(slug);
    }
  }
  const say = (label, names) => names.length && console.log(`${label}: ${names.join(", ")}`);
  say("reloading", done);
  say("no open session", closed);
  say("not yet, because the session is busy, holds a draft or the IDE is closed; it reloads when it can within 2 hours", [...open.keys()]);
  say("ask the user to run /track reload there", targets.filter((t) => t.owner !== "claude").map((t) => `${t.track} (${t.owner})`));
}

function statusOf(request) {
  try { return JSON.parse(fs.readFileSync(request, "utf8")).status; } catch { return ""; /* being written, or gone */ }
}

function accept(slug) {
  const file = path.join(resolveTracksDir(), `${slug}.md`);
  if (!fs.existsSync(file)) fail(`no track "${slug}" in ${resolveTracksDir()}`);
  const dir = requestsDir();
  const asked = [];
  let reloads = 0;
  for (const f of fs.existsSync(dir) ? fs.readdirSync(dir).sort() : []) {
    if (!f.endsWith(".json")) continue;
    let request;
    try { request = JSON.parse(fs.readFileSync(path.join(dir, f), "utf8")); } catch { continue; }
    if (request.track !== slug) continue;
    fs.rmSync(path.join(dir, f), { force: true });
    if (request.kind === "reload") reloads++;
    else asked.push(`- from ${request.from}: ${request.text}`);
  }
  if (reloads && !asked.length) return console.log("RELOAD ONLY: follow \"Catch up in the same session\" in the skill. Read, change nothing, and do not start or continue any work.");
  console.log(asked.length ? `asked to start now:\n${asked.join("\n")}` : "no start request; ask the user which inbox entry to start");
  console.log(`open inbox:\n${openInbox(fs.readFileSync(file, "utf8")).join("\n") || "none"}`);
}

function changedFiles(dir) {
  const files = new Set();
  const add = (out) => out.split(/\r?\n/).filter(Boolean).forEach((f) => files.add(f));
  try {
    const base = baseBranch(dir);
    if (base) add(git(dir, "diff", "--name-only", `${base}...HEAD`));
    add(git(dir, "diff", "--name-only", "HEAD"));
    add(git(dir, "ls-files", "--others", "--exclude-standard"));
  } catch { /* not a worktree any more */ }
  return files;
}

// A repository that is not cloned here is taken to have the owner of the current one.
function repoSlug(repo) {
  const slugOf = (dir) => git(dir, "remote", "get-url", "origin").match(/github\.com[/:]([\w.-]+\/[\w.-]+?)(?:\.git)?$/)[1];
  const clone = path.join(scope, repo);
  return fs.existsSync(clone) ? slugOf(clone) : `${slugOf(".").split("/")[0]}/${repo}`;
}

const STALE_DAYS = 3;
const BLOCKED_DAYS = 5;

async function check() {
  const list = trackFiles(resolveTracksDir()).map((f) => parseTrackFile(f));
  const problems = [];
  const report = (kind, tracksInvolved, text) => problems.push({ kind, tracks: tracksInvolved, text });

  const holders = new Map();
  for (const t of list) for (const c of new Set(t.claims)) holders.set(c, [...(holders.get(c) || []), t.track]);
  for (const [ref, who] of holders) if (who.length > 1) report("claim", who, `${ref} is claimed by ${who.join(" and ")}`);

  const found = discoverWorktrees();
  const owners = new Map();
  for (const t of list) for (const w of t.worktrees) if (w.exists) owners.set(norm(w.path), [...(owners.get(norm(w.path)) || []), t.track]);
  const trees = [];
  for (const w of found) {
    const who = owners.get(norm(w.path)) || [];
    if (!who.length) report("worktree", [], `${w.path} (${w.branch || "detached"}) belongs to no track`);
    if (who.length > 1) report("worktree", who, `${w.path} is listed by ${who.join(" and ")}`);
    // A detached checkout is there to read or compare; it is not work that will be merged.
    if (w.branch) trees.push({ ...w, track: who[0] || "", files: changedFiles(w.path) });
  }
  for (let i = 0; i < trees.length; i++) {
    for (let j = i + 1; j < trees.length; j++) {
      const [a, b] = [trees[i], trees[j]];
      if (a.repo !== b.repo || (a.track && a.track === b.track)) continue;
      const both = [...a.files].filter((f) => b.files.has(f));
      if (both.length) {
        const more = both.length > 5 ? ` and ${both.length - 5} more` : "";
        report("files", [a.track, b.track].filter(Boolean), `${a.track || "no track"} (${a.branch}) and ${b.track || "no track"} (${b.branch}) both change ${both.slice(0, 5).join(", ")}${more}`);
      }
    }
  }

  for (const t of list) {
    for (const w of t.worktrees) if (!w.exists) report("stale", [t.track], `${t.track} lists a worktree that is gone: ${w.path}`);
    if (!t.scope || /^Not agreed yet/i.test(t.scope)) report("scope", [t.track], `${t.track} has no agreed Scope`);
    const days = (Date.now() - Date.parse(t.updated_at)) / 864e5;
    if (t.status === "active" && days > STALE_DAYS) report("stale", [t.track], `${t.track} is active but was last updated ${Math.floor(days)} days ago`);
  }

  for (const t of list) if (t.blocked && t.blockedDays >= BLOCKED_DAYS) report("blocked", [t.track], `${t.track} is blocked: ${blockedText(t)}`);

  if (args.includes("--remote")) {
    const blockers = new Map();
    for (const t of list) if (t.blocked && t.blockedOn) blockers.set(t.blockedOn, [...(blockers.get(t.blockedOn) || []), t.track]);
    const refs = [...new Set([...holders.keys(), ...blockers.keys()])].filter((ref) => /#\d+$/.test(ref));
    await Promise.all(refs.map(async (ref) => {
      const who = [...new Set([...(holders.get(ref) || []), ...(blockers.get(ref) || [])])];
      const [repo, number] = ref.split("#");
      try {
        const slug = repoSlug(repo);
        const state = await new Promise((ok, no) => execFile("gh", ["api", `repos/${slug}/issues/${number}`, "--jq", ".state"], (err, out) => (err ? no(err) : ok(out.trim()))));
        if (state === "closed" && holders.has(ref)) report("stale", holders.get(ref), `${holders.get(ref).join(" and ")} still claims ${ref}, which is closed`);
        if (state === "closed" && blockers.has(ref)) report("free", blockers.get(ref), `${blockers.get(ref).join(" and ")} may go on: blocked on ${ref}, which is closed`);
      } catch {
        report("remote", who, `could not read the state of ${ref}`);
      }
    }));
  }

  if (args.includes("--json")) return console.log(JSON.stringify(problems, null, 2));
  if (!problems.length) return console.log("no conflicts");
  for (const p of problems) console.log(`${p.kind.padEnd(8)}  ${p.text}`);
}

// Everything needed to answer "where are we?" in one read: what each track says, whether its session moved on
// after the track was saved, and with --remote the open pull requests.
async function overview(only) {
  const list = trackFiles(resolveTracksDir()).map((f) => ({ ...parseTrackFile(f), body: fs.readFileSync(f, "utf8").replace(/\r\n/g, "\n") }));
  const unknown = only.filter((slug) => !list.some((t) => t.track === slug));
  if (unknown.length) fail(`no track ${unknown.join(", ")}`);
  const sessions = allSessions();
  const day = (d) => (Number.isNaN(d.getTime()) ? "unknown" : localIso(d).slice(0, 16).replace("T", " "));

  for (const t of list.filter((x) => !only.length || only.includes(x.track))) {
    const saved = new Date(t.updated_at);
    const session = sessions.find((s) => s.agent === t.owner && s.title.toLowerCase() === t.title.toLowerCase());
    console.log(`\n# ${t.title} (${t.track}), ${t.owner}, ${t.status}`);
    console.log(`track saved ${day(saved)}; session last active ${session ? day(session.updated) : "not found"}`);
    // Saving the track writes to the transcript too, so allow for the end of that turn.
    if (session && session.updated - saved > 30 * 60 * 1000) console.log(`NOTE: the session went on after the track was saved; see: show ${session.id.slice(0, 13)}`);
    if (t.waiting) console.log(`WAITS FOR THE USER: ${t.waiting}`);
    if (t.blocked) console.log(`BLOCKED: ${blockedText(t)}`);
    console.log(`now: ${t.now || "-"}`);
    if (t.claims.length) console.log(`claims: ${t.claims.join(", ")}`);
    for (const w of t.worktrees) console.log(`worktree: ${path.basename(w.path)} (${w.branch})${w.pr ? ` #${w.pr}` : ""}${w.exists ? "" : " GONE"}${w.dirty ? " uncommitted changes" : ""}`);
    const open = openInbox(t.body);
    if (open.length) console.log(`inbox:\n${open.map((l) => clip(l, 400)).join("\n")}`);
    for (const name of ["Next", "Pending decisions"]) {
      const text = sectionText(t.body, name);
      if (text && !/^(-|1\.)?\s*(None\.?)?$/i.test(text)) console.log(`${name.toLowerCase()}:\n${clip(text, 1200)}`);
    }
  }

  if (args.includes("--remote")) {
    const origins = new Set();
    const repos = fs.readdirSync(scope, { withFileTypes: true }).filter((e) => {
      if (!e.isDirectory() || !fs.existsSync(path.join(scope, e.name, ".git"))) return false;
      try {
        // A second clone or a worktree of the same repository has the same pull requests.
        const origin = git(path.join(scope, e.name), "remote", "get-url", "origin");
        return !origins.has(origin) && !!origins.add(origin);
      } catch {
        return false;
      }
    }).map((e) => e.name);
    const used = new Set([currentRepo(), ...discoverWorktrees().map((w) => w.repo), ...list.flatMap((t) => t.claims.map((c) => c.split("#")[0]))]);
    const fields = "number,title,headRefName,isDraft,reviewDecision,statusCheckRollup,author";
    const query = `.[] | "#\\(.number) \\(.title) [\\(.headRefName)] by \\(.author.login)\\(if .isDraft then ", draft" else "" end), review: \\(.reviewDecision // "" | if . == "" then "none" else . end), failing checks: \\([.statusCheckRollup[]? | select((.conclusion // .state) == "FAILURE")] | length)"`;
    const results = await Promise.all(repos.filter((r) => used.has(r)).map((repo) => new Promise((ok) => {
      execFile("gh", ["pr", "list", "--limit", "30", "--json", fields, "--jq", query], { cwd: path.join(scope, repo) }, (err, out) => ok(`\n# Open pull requests in ${repo}\n${err ? "could not read them" : out.trim() || "none"}`));
    })));
    results.forEach((r) => console.log(r));
  }
  console.log("\n# Conflicts and stale tracks");
  await check();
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
    console.log(`${"TRACK".padEnd(14)}  ${"OWNER".padEnd(11)}  ${"STATUS".padEnd(12)}  ${"UPDATED".padEnd(16)}  ${"WT".padEnd(2)}  NOW OR GOAL`);
    for (const t of list) {
      const upd = String(t.updated_at).slice(0, 16).replace("T", " ");
      const label = t.archived ? `${t.track} (arch)` : t.track;
      console.log(`${label.padEnd(14)}  ${t.owner.padEnd(11)}  ${t.status.padEnd(12)}  ${upd.padEnd(16)}  ${String(t.worktrees.length).padEnd(2)}  ${oneLine(t.now || t.goal || t.title, 60)}`);
      if (t.waiting) console.log(`${"".padEnd(14)}  pending: ${t.waiting}`);
      if (t.blocked) console.log(`${"".padEnd(14)}  blocked: ${blockedText(t)}`);
      if (t.claims.length) console.log(`${"".padEnd(14)}  claims: ${t.claims.join(", ")}`);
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
else if (cmd === "claim" && positional.length > 1) claim(positional[0], positional.slice(1));
else if (cmd === "release" && positional.length > 1) release(positional[0], positional.slice(1));
else if (cmd === "now" && positional.length > 1) setNow(positional[0], positional.slice(1).join(" "));
else if (cmd === "wait" && args.length > 2) setWaiting(positional[0], positional.slice(1).join(" ").trim());
else if (cmd === "block" && positional.length > 1) setBlocked(positional[0], positional.slice(1).join(" ").trim());
else if (cmd === "hook") await hook(positional[0]).catch(() => {});
else if (cmd === "inbox" && positional.length > 1) inbox(positional[0], positional.slice(1).join(" "));
else if (cmd === "start" && positional.length > 1) await start(positional[0], positional.slice(1).join(" "));
else if (cmd === "reload" && (positional.length || args.includes("--all"))) await reload(positional);
else if (cmd === "accept" && positional.length === 1) accept(positional[0]);
else if (cmd === "check") await check();
else if (cmd === "overview") await overview(positional);
else {
  console.error("usage: sessions.mjs list [--agent claude|codex] [--scope dir] [--limit N] [--all]\n       sessions.mjs show <title|id> [--agent claude|codex] [--scope dir] [--turns N] [--chars N]\n       sessions.mjs tracks [--scope dir] [--json] [--all]\n       sessions.mjs claim|release <track> <ref...>\n       sessions.mjs now <track> <text>\n       sessions.mjs wait <track> <text>\n       sessions.mjs block <track> <text> [--on <ref>]\n       sessions.mjs inbox <track> <text> --from <track>\n       sessions.mjs start <track> <text> --from <track>\n       sessions.mjs reload <track...>|--all --from <track>\n       sessions.mjs accept <track>\n       sessions.mjs check [--remote] [--json]\n       sessions.mjs overview [<track>...] [--remote]");
  process.exit(1);
}
