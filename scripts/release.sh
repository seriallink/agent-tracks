#!/usr/bin/env bash
# Publishes the version in build.gradle.kts, or promotes one that was tried in the IDE.
#
#   scripts/release.sh publish <notes.md>    pre-release of the pushed commit
#   scripts/release.sh promote <version>     makes it the version the update address offers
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

case "${1:-}" in
  publish)
    notes=${2:?notes file}
    version=$(sed -n 's/^version = "\(.*\)"$/\1/p' build.gradle.kts)
    git fetch -q origin
    if [ -n "$(git status --porcelain)" ] || [ "$(git rev-parse HEAD)" != "$(git rev-parse origin/main)" ]; then
      echo "commit and push first: a release is built from what is on main" >&2
      exit 1
    fi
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
  *)
    sed -n '2,8p' "$0" >&2
    exit 1
    ;;
esac
