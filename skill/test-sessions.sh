#!/usr/bin/env bash
# Exercises the track commands in a throwaway workspace; never touches real tracks.
S=$1
W=$(mktemp -d)
trap 'rm -rf "$W"' EXIT
export GIT_CONFIG_GLOBAL=/dev/null GIT_AUTHOR_NAME=t GIT_AUTHOR_EMAIL=t@t GIT_COMMITTER_NAME=t GIT_COMMITTER_EMAIL=t@t
mkdir -p "$W/.agents/tracks" "$W/lib"
cd "$W/lib" && git init -q -b master . && echo a > a.go && echo b > b.go && git add . && git commit -q -m i
git update-ref refs/remotes/origin/master HEAD
git worktree add -q -b fix/x .worktrees/x && git worktree add -q -b feat/y .worktrees/y
echo 1 >> .worktrees/x/a.go; echo 2 >> .worktrees/y/a.go
WW=$(cygpath -m "$W")
mk() { printf -- '---\ntrack: %s\ntitle: %s\nowner: claude\nstatus: active\nupdated_at: %s\nsession:\n  agent: claude\n  url: "claude-code://%s"\nworktrees:\n  - path: %s/lib/.worktrees/%s\n    branch: b\n---\n\n## Goal\n\nG %s.\n\n## Done and verified\n\n- old\n' "$1" "$1" "$3" "$1" "$WW" "$2" "$1" > "$W/.agents/tracks/$1.md"; }
mk fixes x "$(date -Iseconds)"; mk features y 2020-01-01T00:00:00-03:00
fails=0
ok() { if eval "$2"; then echo "ok   $1"; else echo "FAIL $1"; fails=$((fails+1)); fi; }
T="$W/.agents/tracks"
node "$S" claim fixes '#12' https://github.com/o/lib/pull/13 ghsa-ABCD-1234-xy9z >/dev/null
ok "claims are normalized" "grep -q '^claims: \"lib#12, lib#13, GHSA-abcd-1234-xy9z\"' $T/fixes.md"
node "$S" claim features o/lib#12 2>"$W/err"; code=$?
ok "a taken claim exits 3" "[ $code = 3 ] && grep -q 'belongs to track \"fixes\"' $W/err && ! grep -q '^claims' $T/features.md"
node "$S" release fixes 12 >/dev/null; node "$S" claim features 12 >/dev/null
ok "a released claim can be taken" "grep -q '^claims: \"lib#12\"' $T/features.md"
node "$S" now features 'Say "hi" now' >/dev/null
ok "now is stored on one line" "grep -q \"^now: \\\"Say 'hi' now\\\"\" $T/features.md"
before=$(grep updated_at $T/fixes.md); node "$S" inbox fixes 'look at \d and $1' --from features >/dev/null; node "$S" inbox fixes 'second' --from features >/dev/null
ok "inbox keeps order, text and updated_at" "[ \"\$(grep -c 'from features' $T/fixes.md)\" = 2 ] && grep -qF 'look at \\d and \$1' $T/fixes.md && [ \"$before\" = \"\$(grep updated_at $T/fixes.md)\" ] && grep -q '^- old' $T/fixes.md"
node "$S" check > "$W/out"
ok "check reports overlapping files" "grep -q 'both change a.go' $W/out"
ok "check reports a missing scope" "grep -q 'fixes has no agreed Scope' $W/out"
git update-ref refs/remotes/origin/main HEAD; git -C .worktrees/x commit -qam x 2>/dev/null; git update-ref refs/remotes/origin/dev fix/x
git worktree add -q -b feat/z .worktrees/z origin/dev; node "$S" check > "$W/out"
ok "a branch from dev is compared with dev" "! grep -q 'feat/z.*both change' $W/out"
node "$S" overview > "$W/out"
ok "overview shows now, claims and the open inbox" "grep -q \"^now: Say 'hi' now\" $W/out && grep -q '^claims: lib#13' $W/out && grep -q 'from features: second' $W/out"
node "$S" overview --remote fixes > "$W/out" 2>/dev/null
ok "overview can show one track" "grep -q '^# fixes' $W/out && ! grep -q '^# features' $W/out"
node "$S" start fixes 'do "this" now' --from features --wait 20 > "$W/out" & pid=$!
until ls $T/.requests/*-fixes.json >/dev/null 2>&1; do sleep 0.1; done
timeout 4 node "$S" claim fixes 99 >/dev/null 2>&1; r=$?
ok "tracks stay writable while a start waits" "[ $r = 0 ]"
node "$S" accept fixes > "$W/acc"; wait $pid
ok "start waits until the track accepts" "grep -q 'fixes accepted and is starting' $W/out && [ -z \"\$(ls $T/.requests)\" ]"
ok "accept names the request and leaves it in the inbox" "grep -qF 'from features: do \"this\" now' $W/acc && grep -qF 'do \"this\" now' $T/fixes.md"
cp $T/fixes.md "$W/before.md"
node "$S" reload --all --from features --wait 20 > "$W/out" & pid=$!
until ls $T/.requests/*-fixes.json >/dev/null 2>&1; do sleep 0.1; done
node "$S" accept fixes > "$W/acc"; wait $pid
ok "a reload is accepted as a reload, and leaves no work behind" "grep -q '^reloading: fixes$' $W/out && grep -q 'RELOAD ONLY' $W/acc && ! grep -q inbox $W/acc && cmp -s $W/before.md $T/fixes.md"
node "$S" reload fixes --from features --wait 20 > "$W/out" & pid=$!
until ls $T/.requests/*-fixes.json >/dev/null 2>&1; do sleep 0.1; done
sed -i 's/"status":"pending"/"status":"closed"/' $T/.requests/*-fixes.json; wait $pid
ok "a reload says when a track has no open session" "grep -q '^no open session: fixes$' $W/out && [ -z \"\$(ls $T/.requests)\" ]"
node "$S" start fixes later --from features --wait 0 > "$W/out"
ok "start says when nothing took the request" "grep -q 'not started yet' $W/out"
node "$S" start fixes x --from fixes 2>/dev/null; r=$?
ok "a track cannot start itself" "[ $r = 1 ]"
node "$S" wait fixes 'Approve "A" or B' >/dev/null
ok "wait records what the user has to do" "grep -q \"^waiting: \\\"Approve 'A' or B\\\"\" $T/fixes.md && grep -q '^status: waiting-user' $T/fixes.md"
node "$S" overview fixes | grep -q "WAITS FOR THE USER: Approve"; r=$?
ok "overview shows what waits for the user" "[ $r = 0 ]"
printf '{"type":"custom-title","customTitle":"Fixes"}\n' > "$W/t.jsonl"
hk() { printf '{"cwd":"%s/lib","transcript_path":"%s/t.jsonl","stop_hook_active":%s,"last_assistant_message":"%s"}' "$WW" "$WW" "$2" "$3" | node "$S" hook "$1"; }
hk prompt false "" > "$W/h1"
ok "the prompt hook recalls what was waiting" "grep -q 'Approve' $W/h1"
hk stop false "Posso seguir?" > "$W/h1"
ok "the stop hook is silent when the wait is recorded" "[ ! -s $W/h1 ]"
node "$S" wait fixes "" >/dev/null
ok "an empty wait clears it" "grep -q '^waiting: \"\"' $T/fixes.md && grep -q '^status: active' $T/fixes.md"
hk stop false "Fiz tudo. **Posso seguir?**" > "$W/h1"; hk stop false "Falta voce? nao: falta você aprovar o PR." > "$W/h2"
ok "the stop hook asks to record an open question" "grep -q '\"decision\":\"block\"' $W/h1 && grep -q block $W/h2"
hk stop true "Posso seguir?" > "$W/h1"; hk stop false "Feito. Veja \`a?\` e https://x.y/?q=1" > "$W/h2"; hk prompt false "" > "$W/h3"
ok "the hooks stay silent otherwise" "[ ! -s $W/h1 ] && [ ! -s $W/h2 ] && [ ! -s $W/h3 ]"
echo 'not json' | node "$S" hook stop > "$W/h1" 2>&1; r=$?
ok "a broken hook input never stops a session" "[ $r = 0 ] && [ ! -s $W/h1 ]"
for i in 1 2 3 4 5 6; do node "$S" claim $([ $((i%2)) = 0 ] && echo fixes || echo features) 77 >/dev/null 2>&1 & done; wait
ok "concurrent claims leave one owner" "[ \$(grep -l 'lib#77' $T/*.md | wc -l) = 1 ]"
ok "the lock is removed" "[ ! -e $T/.lock ]"
ok "session and worktrees survive" "grep -q 'claude-code://fixes' $T/fixes.md && grep -q 'worktrees/x' $T/fixes.md"
(cd "$T" && node "$S" tracks | grep -q features) ; r=$?
ok "tracks works inside the tracks folder" "[ $r = 0 ]"
node "$S" block fixes 'Front: "publish" X' --on other#7 >/dev/null
ok "block records who, what, on what and since when" "grep -q \"^blocked: \\\"Front: 'publish' X\\\"\" $T/fixes.md && grep -q '^blocked_on: \"other#7\"' $T/fixes.md && grep -q '^status: blocked' $T/fixes.md && grep -q '^blocked_since: 20' $T/fixes.md"
sed -i 's/^blocked_since: .*/blocked_since: 2020-01-01T00:00:00-03:00/' $T/fixes.md
node "$S" block fixes 'Front: "publish" X' --on other#7 >/dev/null; node "$S" check > "$W/out"
ok "repeating a block keeps its date, and check reports a long one" "grep -q '^blocked_since: 2020' $T/fixes.md && grep -q '^blocked .*other#7' $W/out"
node "$S" wait fixes 'Decide' >/dev/null; a=$(grep '^status' $T/fixes.md); node "$S" wait fixes "" >/dev/null; b=$(grep '^status' $T/fixes.md); node "$S" block fixes "" >/dev/null; c=$(grep '^status' $T/fixes.md)
ok "pending wins over blocked, and each ends on its own" "[ \"$a|$b|$c\" = 'status: waiting-user|status: blocked|status: active' ]"
mkdir -p "$W/other/none" && (cd "$W/other/none" && git init -q . && node "$S" now fixes x 2>"$W/err"); r=$?
ok "outside a project with tracks the script says so" "[ $r = 1 ] && grep -q 'no tracks here' $W/err"
old="$(dirname "$S")/../handoff/sessions.mjs"
if [ -e "$old" ]; then
  node "$old" now fixes "old path" >/dev/null
  ok "the script still answers at the old path" "grep -q '^now: \"old path\"' $T/fixes.md"
fi
echo "failures: $fails"; exit $fails
