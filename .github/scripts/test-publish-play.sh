#!/usr/bin/env bash
# Runs publish-play.sh end to end against a stubbed `curl`, checking which tracks it publishes to,
# whether it commits, and what it writes to the job summary — the part of the versionCode guard
# test-play-tracks.sh cannot reach. Needs jq and openssl (the throwaway service-account key is
# generated here; nothing secret is stored).
# Run by lint-workflows.yml; locally: bash .github/scripts/test-publish-play.sh
set -euo pipefail

publish_play="$(cd "$(dirname "$0")" && pwd)/publish-play.sh"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
failures=0

# --- Stub curl: logs "<METHOD> <URL>" and answers from canned responses. publish-play.sh passes
# the URL last on every call.
mkdir -p "$work/bin"
cat > "$work/bin/curl" << 'STUB'
#!/usr/bin/env bash
method=GET
args=("$@")
for ((i = 0; i < ${#args[@]}; i++)); do
  [ "${args[$i]}" = "--request" ] && method="${args[$((i + 1))]}"
done
url="${args[${#args[@]} - 1]}"
echo "$method $url" >> "$STUB_LOG"
case "$method $url" in
  "POST https://oauth2.test/token") echo '{"access_token": "test-token"}' ;;
  "POST "*"/edits") echo '{"id": "edit-1"}' ;;
  "POST "*"/bundles?uploadType=media") echo "{\"versionCode\": $STUB_VERSION_CODE}" ;;
  "GET "*"/edits/edit-1/tracks") cat "$STUB_TRACKS_JSON" ;;
  "PUT "*"/edits/edit-1/tracks/"*) echo '{}' ;;
  "POST "*"/edits/edit-1:commit"*) echo '{}' ;;
  "DELETE "*"/edits/edit-1") ;;
  *) echo "unexpected request: $method $url" >&2; exit 22 ;;
esac
STUB
chmod +x "$work/bin/curl"

openssl genrsa -out "$work/key.pem" 2048 2> /dev/null
service_account_json=$(jq -n --rawfile key "$work/key.pem" \
  '{client_email: "ci@test.iam.gserviceaccount.com", token_uri: "https://oauth2.test/token", private_key: $key}')
: > "$work/app.aab"
mkdir -p "$work/whatsnew"

cat > "$work/tracks.json" << 'JSON'
{"tracks": [
  {"track": "internal", "releases": [{"versionCodes": ["320030"], "status": "completed"}]},
  {"track": "alpha", "releases": [{"versionCodes": ["300099"], "status": "completed"}]},
  {"track": "production", "releases": [{"versionCodes": ["300099"], "status": "completed"}]}
]}
JSON

# run <version_code> <tracks> — runs publish-play.sh, leaving its exit code in $status, the request
# log in $work/requests.log and the job summary in $work/summary.md.
run() {
  : > "$work/requests.log"
  : > "$work/summary.md"
  status=0
  PATH="$work/bin:$PATH" STUB_LOG="$work/requests.log" STUB_VERSION_CODE="$1" \
    STUB_TRACKS_JSON="$work/tracks.json" GITHUB_STEP_SUMMARY="$work/summary.md" \
    SERVICE_ACCOUNT_JSON="$service_account_json" PACKAGE_NAME=works.merc.keryx \
    AAB_PATH="$work/app.aab" TRACKS="$2" WHATSNEW_DIR="$work/whatsnew" \
    "$publish_play" > "$work/output.log" 2>&1 || status=$?
}

check() {
  local name="$1" expected="$2" actual="$3"
  if [ "$actual" = "$expected" ]; then
    echo "ok   $name"
  else
    echo "FAIL $name: expected '$expected', got '$actual'"
    failures=$((failures + 1))
  fi
}

put_tracks() {
  grep '^PUT ' "$work/requests.log" | sed 's|.*/tracks/||' | paste -sd ',' - || true
}

requests() {
  grep -c "$1" "$work/requests.log" || true
}

# Some tracks newer: only the older ones are published, and the edit is committed.
run 310199 internal,alpha,production
check "partial: exit status" 0 "$status"
check "partial: tracks published" alpha,production "$(put_tracks)"
check "partial: committed" 1 "$(requests ':commit')"
check "partial: summary published" "- Published to: alpha production" \
  "$(grep '^- Published to:' "$work/summary.md")"
check "partial: summary skipped" "- Skipped (already on a newer or equal versionCode): internal (holds 320030)" \
  "$(grep '^- Skipped' "$work/summary.md")"

# Every track newer or equal: nothing published, nothing committed, the edit deleted, success.
run 300099 alpha,production
check "all skipped: exit status" 0 "$status"
check "all skipped: tracks published" "" "$(put_tracks)"
check "all skipped: committed" 0 "$(requests ':commit')"
check "all skipped: edit deleted" 1 "$(requests '^DELETE ')"
check "all skipped: summary published" "- Published to: none" \
  "$(grep '^- Published to:' "$work/summary.md")"

# Every track older: all published and committed, nothing skipped.
run 330099 internal,alpha,production
check "all published: exit status" 0 "$status"
check "all published: tracks published" internal,alpha,production "$(put_tracks)"
check "all published: committed" 1 "$(requests ':commit')"
check "all published: summary skipped" 0 "$(grep -c '^- Skipped' "$work/summary.md" || true)"

if [ "$failures" -gt 0 ]; then
  echo "--- publish-play.sh output of the last run:"
  cat "$work/output.log"
  echo "::error::$failures publish-play.sh check(s) failed."
  exit 1
fi
