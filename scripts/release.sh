#!/usr/bin/env bash
# Publishes the version in build.gradle.kts, or promotes one that was tried in the IDE.
#
#   scripts/release.sh publish <notes.md>    pre-release of the pushed commit
#   scripts/release.sh promote <version>     makes it the version the update address offers
#   scripts/release.sh check-skill           compares the installed skill with this repository
#
# IDEs update from releases/latest/download/updatePlugins.xml, which GitHub resolves to the
# latest release that is not a pre-release.
set -euo pipefail
cd "$(dirname "$0")/.."

REPO=seriallink/agent-tracks
DIST=build/distributions

# Writes the update file of version $1, which points at its zip on GitHub, to $2.
update_file() {
  sed "s#url=\"[^\"]*\" version=\"[^\"]*\"#url=\"https://github.com/$REPO/releases/download/v$1/agent-tracks-$1.zip\" version=\"$1\"#" \
    "$DIST/updatePlugins.xml" > "$2"
  grep -q "/v$1/agent-tracks-$1.zip\" version=\"$1\"" "$2"
}

# Fails when the skill installed in the user folder is not the one in this repository. The installed
# copy may spell the user folder out where the repository has "~".
check_skill() {
  local home file differs=0
  home=$(cygpath -m "$HOME" 2>/dev/null || echo "$HOME")
  while read -r file; do
    if ! cmp -s <(tr -d '\r' < "skill/$file") \
      <(tr -d '\r' < "$HOME/.agents/skills/$file" 2>/dev/null | sed "s#$home/#~/#g"); then
      echo "the installed skill differs from the repository: $file" >&2
      differs=1
    fi
  done < <(git ls-files skill/track skill/handoff | sed 's#^skill/##')
  return "$differs"
}

case "${1:-}" in
  publish)
    notes=${2:?notes file}
    version=$(sed -n 's/^version = "\(.*\)"$/\1/p' build.gradle.kts)
    git fetch -q origin
    if [ -n "$(git status --porcelain)" ] || [ "$(git rev-parse HEAD)" != "$(git rev-parse origin/main)" ]; then
      echo "commit and push first: a release is built from what is on main" >&2
      exit 1
    fi
    check_skill
    ./gradlew test buildPlugin --console=plain -q
    bash skill/test-sessions.sh "$PWD/skill/track/sessions.mjs"
    out=$(mktemp -d)
    trap 'rm -rf "$out"' EXIT
    update_file "$version" "$out/updatePlugins.xml"
    gh release create "v$version" "$DIST/agent-tracks-$version.zip" "$out/updatePlugins.xml" -R "$REPO" \
      --target "$(git rev-parse HEAD)" --title "v$version" --notes-file "$notes" --prerelease
    ;;
  promote)
    version=${2:?version}
    gh release view "v$version" -R "$REPO" --json assets --jq '.assets[].name' | grep -qx updatePlugins.xml ||
      { echo "v$version has no updatePlugins.xml" >&2; exit 1; }
    gh release edit "v$version" -R "$REPO" --prerelease=false --latest
    ;;
  check-skill)
    check_skill
    ;;
  *)
    sed -n '2,9p' "$0" >&2
    exit 1
    ;;
esac
