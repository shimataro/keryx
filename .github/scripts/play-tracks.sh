#!/usr/bin/env bash
# Google Play track decisions shared by release.yml and publish-play.sh, kept apart from the
# network calls so .github/scripts/test-play-tracks.sh can check them. See docs/build.md's
# "Publishing to Google Play".
#
# Usage:
#   play-tracks.sh resolve <tag> <is_github_prerelease>
#     Prints the comma-separated Play Developer API track ids a release of <tag> goes to.
#   play-tracks.sh select <version_code> <tracks_csv> < tracks.json
#     Reads an edits.tracks.list response on stdin and prints, for each requested track in order,
#     "assign <track>" or "skip <track> <highest_version_code>".
set -euo pipefail

fail() {
  echo "::error::$*" >&2
  exit 1
}

# Track sets, picked by the tag's pre-release label (`alpha` is the API id of Play Console's
# "closed testing", `beta` of "open testing"):
#  - `-alpha[.N]` goes to internal and closed testing;
#  - `-beta[.N]` / `-rc[.N]` also to open testing — and still to internal and closed testing, whose
#    testers do not receive the `beta` track unless they opt in to the open test too;
#  - no label goes to production as well, unless the GitHub Release is flagged as a pre-release:
#    like package-snap's channel selection, a mismatch between the flag and the tag always falls
#    to the narrower set, since a production release can be halted but not recalled.
# A stable release is not sent to `beta`: open testers receive production releases anyway, and
# publishing to an open test that was never set up in Play Console would fail the whole edit.
PLAY_TRACKS_ALPHA=internal,alpha
PLAY_TRACKS_BETA=internal,alpha,beta
PLAY_TRACKS_STABLE=internal,alpha,production

resolve() {
  local tag="$1" is_prerelease="$2" version label=""
  version="${tag#v}"
  if [[ "$version" == *-* ]]; then
    label="${version#*-}"
    label="${label%%.*}"
  fi
  case "$label" in
    alpha) echo "$PLAY_TRACKS_ALPHA" ;;
    beta | rc) echo "$PLAY_TRACKS_BETA" ;;
    "")
      if [ "$is_prerelease" = "true" ]; then
        echo "$PLAY_TRACKS_ALPHA"
      else
        echo "$PLAY_TRACKS_STABLE"
      fi
      ;;
    *) fail "Tag '$tag' has pre-release label '$label'; expected alpha, beta or rc." ;;
  esac
}

# A track already holding this versionCode or a higher one, in any release status, is skipped so
# it never moves back to an older build. A track missing from the response counts as empty.
select_tracks() {
  local version_code="$1" tracks_csv="$2" tracks_json track highest
  [[ "$version_code" =~ ^[0-9]+$ ]] || fail "Invalid versionCode: '$version_code'."
  tracks_json=$(cat)
  IFS=',' read -r -a tracks <<< "$tracks_csv"
  for track in "${tracks[@]}"; do
    highest=$(jq -r --arg track "$track" \
      '[.tracks[]? | select(.track == $track) | .releases[]? | .versionCodes[]? | tonumber] | max // 0' \
      <<< "$tracks_json")
    if [ "$highest" -ge "$version_code" ]; then
      echo "skip $track $highest"
    else
      echo "assign $track"
    fi
  done
}

[ "$#" -ge 1 ] || fail "Usage: play-tracks.sh resolve|select ..."
command="$1"
shift
case "$command" in
  resolve)
    [ "$#" -eq 2 ] || fail "Usage: play-tracks.sh resolve <tag> <is_github_prerelease>"
    resolve "$@"
    ;;
  select)
    [ "$#" -eq 2 ] || fail "Usage: play-tracks.sh select <version_code> <tracks_csv> < tracks.json"
    select_tracks "$@"
    ;;
  *) fail "Unknown command '$command'; expected resolve or select." ;;
esac
