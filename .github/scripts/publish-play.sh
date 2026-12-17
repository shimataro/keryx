#!/usr/bin/env bash
# Publishes one AAB to one or more Google Play tracks in a single, atomic Play Developer API edit.
#
# Play refuses a second upload of an already-used versionCode, so publishing the same build to
# several tracks has to upload it once and then reference that versionCode from every track's
# release, all inside the same edit. The edit is committed only after every step succeeded; on
# any failure it is deleted instead, so a track is never left published without the others.
# A track that already holds this versionCode or a newer one is skipped rather than moved back to
# an older build; if every requested track is skipped, nothing is published and the run still
# succeeds. The guard counts releases in every status, so the newer build may be a draft or halted
# release Play does not serve, or a staged rollout that reaches only part of the users. Published and skipped tracks are listed in the job summary.
#
# Shared by release.yml's publish-play job and publish-play.yml. See docs/build.md's
# "Publishing to Google Play".
#
# Inputs (environment variables):
#   SERVICE_ACCOUNT_JSON  Full contents of the service account's JSON key.
#   PACKAGE_NAME          Application id, e.g. works.merc.keryx.
#   AAB_PATH              Path to the .aab to upload.
#   TRACKS                Comma-separated Play Developer API track ids, e.g. "internal,alpha".
#   WHATSNEW_DIR          Directory of whatsnew-<locale> files (release notes, one per locale).
set -euo pipefail

script_dir=$(dirname "$0")
API="https://androidpublisher.googleapis.com/androidpublisher/v3/applications"
UPLOAD_API="https://androidpublisher.googleapis.com/upload/androidpublisher/v3/applications"
SCOPE="https://www.googleapis.com/auth/androidpublisher"

fail() {
  echo "::error::$*" >&2
  exit 1
}

: "${SERVICE_ACCOUNT_JSON:?SERVICE_ACCOUNT_JSON is not set}"
: "${PACKAGE_NAME:?PACKAGE_NAME is not set}"
: "${AAB_PATH:?AAB_PATH is not set}"
: "${TRACKS:?TRACKS is not set}"
: "${WHATSNEW_DIR:?WHATSNEW_DIR is not set}"

# Validate every track id before touching the network: they are interpolated into URL paths,
# and publish-play.yml takes them from free-form workflow_dispatch input.
# read -a silently drops a trailing empty field, so reject a trailing comma up front.
[[ "$TRACKS" != *, ]] || fail "Invalid Play track list: trailing comma."
IFS=',' read -r -a tracks <<< "$TRACKS"
[ "${#tracks[@]}" -gt 0 ] || fail "TRACKS is empty."
for track in "${tracks[@]}"; do
  [[ "$track" =~ ^[a-z0-9_-]+$ ]] || fail "Invalid Play track id: '$track'."
done
[ -f "$AAB_PATH" ] || fail "AAB not found: $AAB_PATH"

# Release notes, built once and reused for every track.
release_notes='[]'
for file in "$WHATSNEW_DIR"/whatsnew-*; do
  [ -f "$file" ] || continue
  locale="${file##*/whatsnew-}"
  release_notes=$(jq -c --arg language "$locale" --rawfile text "$file" \
    '. + [{language: $language, text: $text}]' <<< "$release_notes")
done

work_dir=$(mktemp -d "${RUNNER_TEMP:-/tmp}/publish-play.XXXXXX")
edit_id=""
access_token=""

cleanup() {
  # Discard an edit that was opened but never committed.
  if [ -n "$edit_id" ] && [ -n "$access_token" ]; then
    echo "Deleting uncommitted edit $edit_id." >&2
    curl --silent --show-error --output /dev/null --request DELETE \
      --header "Authorization: Bearer $access_token" \
      "$API/$PACKAGE_NAME/edits/$edit_id" || true
  fi
  rm -rf "$work_dir"
}
trap cleanup EXIT

base64url() {
  openssl base64 -A | tr '+/' '-_' | tr -d '='
}

# api METHOD URL [curl args...] — prints the response body; on an HTTP error, reports the body
# on stderr and fails. Never echoes the Authorization header.
api() {
  local method="$1" url="$2" response
  shift 2
  if ! response=$(curl --silent --show-error --fail-with-body --request "$method" \
    --header "Authorization: Bearer $access_token" "$@" "$url"); then
    echo "::error::Play API $method $url failed: $response" >&2
    return 1
  fi
  printf '%s' "$response"
}

# --- Access token (OAuth 2.0 JWT bearer grant for a service account) ---
client_email=$(jq -er .client_email <<< "$SERVICE_ACCOUNT_JSON") || fail "client_email missing from service account JSON."
token_uri=$(jq -er '.token_uri // "https://oauth2.googleapis.com/token"' <<< "$SERVICE_ACCOUNT_JSON")
key_file="$work_dir/key.pem"
(umask 077 && jq -er .private_key <<< "$SERVICE_ACCOUNT_JSON" > "$key_file") || fail "private_key missing from service account JSON."

now=$(date +%s)
header=$(printf '%s' '{"alg":"RS256","typ":"JWT"}' | base64url)
claims=$(jq -cn --arg iss "$client_email" --arg scope "$SCOPE" --arg aud "$token_uri" \
  --argjson iat "$now" --argjson exp "$((now + 600))" \
  '{iss: $iss, scope: $scope, aud: $aud, iat: $iat, exp: $exp}' | base64url)
signature=$(printf '%s' "$header.$claims" | openssl dgst -sha256 -sign "$key_file" -binary | base64url)
rm -f "$key_file"

token_response=$(curl --silent --show-error --fail-with-body --request POST \
  --data-urlencode "grant_type=urn:ietf:params:oauth:grant-type:jwt-bearer" \
  --data-urlencode "assertion=$header.$claims.$signature" \
  "$token_uri") || fail "Failed to obtain an access token: $token_response"
access_token=$(jq -er .access_token <<< "$token_response") || fail "Token response carried no access_token."
echo "::add-mask::$access_token"

# --- Edit: upload once, assign to every track, commit ---
edit_id=$(api POST "$API/$PACKAGE_NAME/edits" | jq -er .id)
echo "Opened edit $edit_id."

version_code=$(api POST "$UPLOAD_API/$PACKAGE_NAME/edits/$edit_id/bundles?uploadType=media" \
  --header "Content-Type: application/octet-stream" \
  --data-binary "@$AAB_PATH" | jq -er .versionCode)
echo "Uploaded bundle as versionCode $version_code."

# Never move a track back to an older build: a release run for an older tag can reach this point
# after a newer one (parallel runs, a publish-play.yml retry, or a stable hotfix cut after a newer
# pre-release already went to the shared testing tracks). play-tracks.sh's `select` skips any
# track already holding this versionCode or a higher one. Reading the tracks inside this same edit
# makes the check race-free: committing any other edit for the app, or opening a new one as this
# service account, invalidates this edit, so its commit below fails instead of acting on what it
# read here (https://developers.google.com/android-publisher/concurrency-considerations).
current_tracks=$(api GET "$API/$PACKAGE_NAME/edits/$edit_id/tracks")
decisions=$("$script_dir/play-tracks.sh" select "$version_code" "$TRACKS" <<< "$current_tracks")
assigned_tracks=()
skipped_tracks=()
while read -r decision track highest; do
  case "$decision" in
    assign) assigned_tracks+=("$track") ;;
    skip)
      skipped_tracks+=("$track (holds $highest)")
      echo "::warning::Track '$track' already holds versionCode $highest (>= $version_code); leaving it unchanged."
      ;;
    *) fail "Unexpected play-tracks.sh select output: '$decision $track $highest'." ;;
  esac
done <<< "$decisions"

# Job summary: which tracks this run published to and which it left alone, so a skipped production
# track is visible without reading the log.
write_summary() {
  [ -n "${GITHUB_STEP_SUMMARY:-}" ] || return 0
  {
    echo "### Google Play: versionCode $version_code"
    echo
    echo "- Published to: ${assigned_tracks[*]:-none}"
    if [ "${#skipped_tracks[@]}" -gt 0 ]; then
      local joined
      joined=$(printf '%s, ' "${skipped_tracks[@]}")
      echo "- Skipped (already on a newer or equal versionCode): ${joined%, }"
    fi
  } >> "$GITHUB_STEP_SUMMARY"
}

# Every requested track already holds this build or a newer one, in any release status (so possibly
# a draft or halted release, or a staged rollout reaching only part of the users) — a maintenance release of an older line, or a run that arrived after
# a newer one. Moving a track back is never wanted, so this is not a failure:
# publish nothing (the cleanup trap deletes the uncommitted edit) and succeed.
if [ "${#assigned_tracks[@]}" -eq 0 ]; then
  echo "::warning::Every requested track already holds versionCode $version_code or a newer one; nothing published."
  write_summary
  exit 0
fi

for track in "${assigned_tracks[@]}"; do
  body=$(jq -cn --arg track "$track" --arg versionCode "$version_code" --argjson notes "$release_notes" \
    '{track: $track, releases: [{versionCodes: [$versionCode], status: "completed"}
      + (if ($notes | length) > 0 then {releaseNotes: $notes} else {} end)]}')
  api PUT "$API/$PACKAGE_NAME/edits/$edit_id/tracks/$track" \
    --header "Content-Type: application/json" --data "$body" > /dev/null
  echo "Assigned versionCode $version_code to track '$track'."
done

# tracks.update above replaces each track's release, so a newer build superseding an older one
# still in review is the intended outcome: cancel that review and submit this edit. Stated
# explicitly rather than relying on the API default; ERROR_IF_IN_REVIEW would instead fail
# release.yml's automatic publish until the older review finished.
api POST "$API/$PACKAGE_NAME/edits/$edit_id:commit?changesInReviewBehavior=CANCEL_IN_REVIEW_AND_SUBMIT" > /dev/null
edit_id=""
echo "Committed: versionCode $version_code published to ${assigned_tracks[*]}."
write_summary
