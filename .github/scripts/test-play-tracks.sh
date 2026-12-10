#!/usr/bin/env bash
# Checks play-tracks.sh against the track table in docs/build.md's "Publishing to Google Play".
# Run by lint-workflows.yml; locally: bash .github/scripts/test-play-tracks.sh
set -euo pipefail

play_tracks="$(dirname "$0")/play-tracks.sh"
failures=0

check() {
  local name="$1" expected="$2" actual="$3"
  if [ "$actual" = "$expected" ]; then
    echo "ok   $name"
  else
    echo "FAIL $name: expected '$expected', got '$actual'"
    failures=$((failures + 1))
  fi
}

resolve() {
  "$play_tracks" resolve "$1" "$2" 2> /dev/null || echo "<error>"
}

check "resolve v0.31.0 (flag off)" internal,alpha,production "$(resolve v0.31.0 false)"
check "resolve v0.31.0 (flag on)" internal,alpha "$(resolve v0.31.0 true)"
check "resolve v0.31.0-alpha" internal,alpha "$(resolve v0.31.0-alpha false)"
check "resolve v0.31.0-alpha.2" internal,alpha "$(resolve v0.31.0-alpha.2 true)"
check "resolve v0.31.0-beta" internal,alpha,beta "$(resolve v0.31.0-beta false)"
check "resolve v0.31.0-beta.1" internal,alpha,beta "$(resolve v0.31.0-beta.1 true)"
check "resolve v0.31.0-rc" internal,alpha,beta "$(resolve v0.31.0-rc true)"
check "resolve v0.31.0-rc.3" internal,alpha,beta "$(resolve v0.31.0-rc.3 false)"
check "resolve v0.31.0-foo" "<error>" "$(resolve v0.31.0-foo true)"
# versionCodeOf accepts a numbered label only as `.N`, so an undotted `rc1` is refused too.
check "resolve v0.31.0-rc1" "<error>" "$(resolve v0.31.0-rc1 true)"

select_tracks() {
  "$play_tracks" select "$1" "$2" <<< "$3" | paste -sd ';' -
}

tracks_json='{"tracks": [
  {"track": "internal", "releases": [{"versionCodes": ["300099"], "status": "completed"}]},
  {"track": "alpha", "releases": [{"versionCodes": ["320030"], "status": "completed"}]},
  {"track": "production", "releases": [
    {"versionCodes": ["300099"], "status": "completed"},
    {"versionCodes": ["310199"], "status": "draft"}
  ]},
  {"track": "beta"}
]}'

check "select: every track older" "assign internal;assign alpha;assign production" \
  "$(select_tracks 330099 internal,alpha,production "$tracks_json")"
check "select: some tracks newer or equal" "assign internal;skip alpha 320030;skip production 310199" \
  "$(select_tracks 310199 internal,alpha,production "$tracks_json")"
check "select: every track newer" "skip internal 300099;skip alpha 320030;skip production 310199" \
  "$(select_tracks 300050 internal,alpha,production "$tracks_json")"
check "select: equal versionCode is skipped" "skip alpha 320030" \
  "$(select_tracks 320030 alpha "$tracks_json")"
check "select: track with no releases" "assign beta" \
  "$(select_tracks 300099 beta "$tracks_json")"
check "select: track missing from the response" "assign internal" \
  "$(select_tracks 1 internal '{}')"

if [ "$failures" -gt 0 ]; then
  echo "::error::$failures play-tracks.sh check(s) failed."
  exit 1
fi
