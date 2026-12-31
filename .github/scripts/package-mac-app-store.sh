#!/usr/bin/env bash
# Builds, signs (Apple Distribution, Mac Installer Distribution), validates and uploads the SwiftUI
# macOS app to App Store Connect.
#
# Uploading only adds a build: attaching it to an App Store version and submitting it for review is
# app-store-connect.sh's `submit`, which publish-app-store.yml runs afterwards. This is
# package-ios-app-store.sh for the KeryxMacAppStore scheme, which leaves Sparkle out. A Mac build
# goes up as an installer package, so the export needs an installer certificate as well, and what
# gets checked is the app inside that package.
#
# Used by publish-app-store.yml. See docs/build.md's "Publishing to the App Store".
#
# Inputs (environment variables):
#   VERSION                   Marketing version, x.y.z (CFBundleShortVersionString); App Store
#                             versions take no pre-release suffix.
#   BUILD_NUMBER              Positive integer not yet uploaded for VERSION (CFBundleVersion); see
#                             app-store-connect.sh's `next-build-number`.
#   DERIVED_DATA              xcodebuild -derivedDataPath.
#   APPLE_TEAM_ID             Team ID of the signing certificates.
#   PROVISIONING_PROFILE_PATH Mac App Store Connect distribution profile for works.merc.keryx.
#   SHARE_EXTENSION_PROVISIONING_PROFILE_PATH
#                             Mac App Store Connect distribution profile for works.merc.keryx.share,
#                             the share extension the app embeds.
#   ASC_KEY_DIR               Directory holding the App Store Connect API key as AuthKey_<id>.p8
#                             (where altool looks for it).
#   ASC_KEY_ID                Its key ID.
#   ASC_ISSUER_ID             The team's issuer ID.
#   REPO_ROOT                 Optional checkout to build; defaults to the one this script is in.
#                             publish-app-store.yml takes its scripts from the workflow's own ref
#                             and builds the requested ref, so it sets this.
#   SIGNING_IDENTITY          Optional name or 40-digit SHA-1 of the certificate to sign the app
#                             with; defaults to "Apple Distribution", which is enough when the
#                             keychain holds a single such certificate (as publish-app-store.yml's
#                             does).
#   INSTALLER_SIGNING_IDENTITY
#                             The same for the installer package; defaults to "3rd Party Mac
#                             Developer Installer", the name a Mac Installer Distribution
#                             certificate carries. `xcodebuild -help` also lists a "Mac Installer
#                             Distribution" selector, but with such a certificate in the keychain
#                             the export fails with "No certificate for team ... matching".
#   OAuth client ids (DROPBOX_APP_KEY, ONEDRIVE_CLIENT_ID, GOOGLE_DRIVE_APPLE_CLIENT_ID) are read
#   from the environment by the Gradle build.
#
# The signing identities must already be in a keychain on the search list (publish-app-store.yml
# imports them into a temporary one).
set -euo pipefail

fail() {
  echo "::error::$*" >&2
  exit 1
}

: "${VERSION:?VERSION is not set}"
: "${BUILD_NUMBER:?BUILD_NUMBER is not set}"
: "${DERIVED_DATA:?DERIVED_DATA is not set}"
: "${APPLE_TEAM_ID:?APPLE_TEAM_ID is not set}"
: "${PROVISIONING_PROFILE_PATH:?PROVISIONING_PROFILE_PATH is not set}"
: "${SHARE_EXTENSION_PROVISIONING_PROFILE_PATH:?SHARE_EXTENSION_PROVISIONING_PROFILE_PATH is not set}"
: "${ASC_KEY_DIR:?ASC_KEY_DIR is not set}"
: "${ASC_KEY_ID:?ASC_KEY_ID is not set}"
: "${ASC_ISSUER_ID:?ASC_ISSUER_ID is not set}"
signing_identity="${SIGNING_IDENTITY:-Apple Distribution}"
installer_signing_identity="${INSTALLER_SIGNING_IDENTITY:-3rd Party Mac Developer Installer}"

[[ "$VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || fail "Invalid version: '$VERSION' (expected x.y.z)."
[[ "$BUILD_NUMBER" =~ ^[1-9][0-9]*$ ]] || fail "Invalid build number: '$BUILD_NUMBER'."
[[ "$APPLE_TEAM_ID" =~ ^[A-Z0-9]{10}$ ]] || fail "Invalid Apple team id."
[[ "$ASC_KEY_ID" =~ ^[A-Z0-9]{10}$ ]] || fail "Invalid App Store Connect key ID."
# The identities are written into an xcconfig and a plist below, so accept only what a certificate
# name or SHA-1 can contain.
identity_pattern='^[A-Za-z0-9 :().,-]+$'
[[ "$signing_identity" =~ $identity_pattern ]] || fail "Unexpected characters in SIGNING_IDENTITY."
[[ "$installer_signing_identity" =~ $identity_pattern ]] \
  || fail "Unexpected characters in INSTALLER_SIGNING_IDENTITY."
[ -s "$PROVISIONING_PROFILE_PATH" ] || fail "Provisioning profile not found: $PROVISIONING_PROFILE_PATH"
[ -s "$SHARE_EXTENSION_PROVISIONING_PROFILE_PATH" ] \
  || fail "Provisioning profile not found: $SHARE_EXTENSION_PROVISIONING_PROFILE_PATH"
[ -s "$ASC_KEY_DIR/AuthKey_$ASC_KEY_ID.p8" ] || fail "App Store Connect API key not found in $ASC_KEY_DIR."

root="${REPO_ROOT:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)}"
[ -f "$root/appleApp/project.yml" ] || fail "No appleApp/project.yml under $root."
app_dir="$root/appleApp"
local_xcconfig="$app_dir/Local.xcconfig"

# Local.xcconfig is how the signing settings reach the Xcode project (Shared.xcconfig includes it),
# which keeps them off the xcodebuild command line where they would also apply to Swift package
# targets. A developer's own copy must never be overwritten or deleted.
[ ! -e "$local_xcconfig" ] \
  || fail "$local_xcconfig already exists; refusing to overwrite a local signing configuration."

work="$(mktemp -d)"
installed_profiles=()
cleanup() {
  rm -f "$local_xcconfig"
  rm -rf "$work"
  # Only a profile this run installed: one that was already there is the developer's own.
  if [ "${#installed_profiles[@]}" -gt 0 ]; then rm -f "${installed_profiles[@]}"; fi
}
trap cleanup EXIT

# --- Provisioning profiles: install each and read the name Xcode needs to select it. ---
# install_profile <file> <bundle id>: sets profile_name to the installed profile's name.
install_profile() {
  local source="$1" bundle_id="$2" profile_plist profile_uuid profile_team profile_app_id profiles_dir profile_target
  profile_plist="$work/profile-$bundle_id.plist"
  security cms -D -i "$source" > "$profile_plist"
  profile_name="$(/usr/libexec/PlistBuddy -c 'Print :Name' "$profile_plist")"
  profile_uuid="$(/usr/libexec/PlistBuddy -c 'Print :UUID' "$profile_plist")"
  profile_team="$(/usr/libexec/PlistBuddy -c 'Print :TeamIdentifier:0' "$profile_plist")"
  [ "$profile_team" = "$APPLE_TEAM_ID" ] \
    || fail "The provisioning profile belongs to a different team than APPLE_TEAM_ID."
  [[ "$profile_name" =~ ^[A-Za-z0-9._\ -]+$ ]] || fail "Unexpected characters in the provisioning profile name."
  [[ "$profile_uuid" =~ ^[0-9A-Fa-f-]+$ ]] || fail "Unexpected provisioning profile UUID."
  # An App Store profile lists no devices; a development one would not be accepted.
  if /usr/libexec/PlistBuddy -c 'Print :ProvisionedDevices' "$profile_plist" > /dev/null 2>&1; then
    fail "The provisioning profile lists devices; use a Mac App Store Connect distribution profile."
  fi
  # Xcode only loads a macOS profile named <uuid>.provisionprofile (iOS's is .mobileprovision); any
  # other extension is ignored with "No provisioning profile provider found".
  profiles_dir="$HOME/Library/Developer/Xcode/UserData/Provisioning Profiles"
  profile_target="$profiles_dir/$profile_uuid.provisionprofile"
  mkdir -p "$profiles_dir"
  if [ ! -e "$profile_target" ]; then
    cp "$source" "$profile_target"
    installed_profiles+=("$profile_target")
  elif ! cmp -s "$source" "$profile_target"; then
    # Never overwrite the developer's own file, and never sign with a stale copy of the profile.
    fail "A different provisioning profile is already installed at $profile_target; remove or replace it and run again."
  fi
  # Each target signs with its own profile: one made for another App ID would fail the export.
  profile_app_id="$(/usr/libexec/PlistBuddy -c 'Print :Entitlements:application-identifier' "$profile_plist" 2> /dev/null \
    || /usr/libexec/PlistBuddy -c 'Print :Entitlements:com.apple.application-identifier' "$profile_plist")"
  [ "$profile_app_id" = "$APPLE_TEAM_ID.$bundle_id" ] \
    || fail "$source is a profile for $profile_app_id, not $APPLE_TEAM_ID.$bundle_id."
}
install_profile "$PROVISIONING_PROFILE_PATH" works.merc.keryx
app_profile_name="$profile_name"
install_profile "$SHARE_EXTENSION_PROVISIONING_PROFILE_PATH" works.merc.keryx.share
share_profile_name="$profile_name"

cat > "$local_xcconfig" <<EOF
CODE_SIGN_STYLE = Manual
CODE_SIGN_IDENTITY = $signing_identity
DEVELOPMENT_TEAM = $APPLE_TEAM_ID
PROVISIONING_PROFILE_SPECIFIER = $app_profile_name
SHARE_EXTENSION_PROVISIONING_PROFILE_SPECIFIER = $share_profile_name
EOF

# --- Build. The XCFramework and the String Catalog must exist before xcodegen runs. ---
echo "Building the shared framework and the String Catalog..."
(cd "$root" && ./gradlew :shared:assembleKeryxSharedReleaseXCFramework :composeApp:generateStringCatalog)
(cd "$app_dir" && xcodegen generate)

archive="$work/Keryx.xcarchive"
echo "Archiving Keryx $VERSION ($BUILD_NUMBER) for the Mac App Store..."
xcodebuild archive \
  -project "$app_dir/Keryx.xcodeproj" \
  -scheme KeryxMacAppStore \
  -configuration Release \
  -destination 'generic/platform=macOS' \
  -archivePath "$archive" \
  -derivedDataPath "$DERIVED_DATA" \
  MARKETING_VERSION="$VERSION" \
  CURRENT_PROJECT_VERSION="$BUILD_NUMBER"

export_options="$work/ExportOptions.plist"
cat > "$export_options" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>method</key><string>app-store-connect</string>
  <key>destination</key><string>export</string>
  <key>teamID</key><string>$APPLE_TEAM_ID</string>
  <key>signingStyle</key><string>manual</string>
  <key>signingCertificate</key><string>$signing_identity</string>
  <key>installerSigningCertificate</key><string>$installer_signing_identity</string>
  <key>provisioningProfiles</key>
  <dict>
    <key>works.merc.keryx</key><string>$app_profile_name</string>
    <key>works.merc.keryx.share</key><string>$share_profile_name</string>
  </dict>
</dict>
</plist>
EOF

xcodebuild -exportArchive \
  -archivePath "$archive" \
  -exportPath "$work/export" \
  -exportOptionsPlist "$export_options"

pkg="$work/export/Keryx.pkg"
[ -s "$pkg" ] || fail "Export produced no Keryx.pkg."

# --- Check what was exported before spending an upload on it. ---
# Judged by the certificate it names rather than by pkgutil's exit status, which also depends on how
# far the runner trusts the chain; an unsigned package names none.
pkg_signature="$(pkgutil --check-signature "$pkg" 2>&1 || true)"
grep -Eq "(3rd Party Mac Developer Installer|Mac Installer Distribution).*\($APPLE_TEAM_ID\)" <<< "$pkg_signature" \
  || fail "Keryx.pkg is not signed with team $APPLE_TEAM_ID's Mac Installer Distribution certificate."

pkgutil --expand-full "$pkg" "$work/pkg"
app="$(find "$work/pkg" -type d -name Keryx.app -prune)"
[ -n "$app" ] && [ -d "$app" ] || fail "Keryx.pkg contains no single Keryx.app."
"$app_dir/Scripts/verify-store-requirements.sh" --mac-app-store "$app"

codesign --verify --deep --strict --verbose=2 "$app" || fail "Signature check failed: $app"
# Captured first: `codesign ... | grep -q` would make grep quit at its match and codesign die of
# SIGPIPE, which `set -o pipefail` reports as a failure.
app_details="$(codesign -dv --verbose=4 "$app" 2>&1)"
grep -q "^TeamIdentifier=$APPLE_TEAM_ID\$" <<< "$app_details" \
  || fail "$app is not signed by team $APPLE_TEAM_ID."
grep -q '^Authority=Apple Distribution' <<< "$app_details" \
  || fail "$app is not signed with an Apple Distribution certificate."
[ -s "$app/Contents/embedded.provisionprofile" ] || fail "$app has no embedded provisioning profile."

# Checked here rather than in verify-store-requirements.sh, whose CI runs see no signature. Mac
# App Store apps must be sandboxed, and Sparkle's mach-lookup exception has no place in this build.
entitlements="$work/entitlements.plist"
codesign -d --entitlements - --xml "$app" > "$entitlements" 2> /dev/null \
  || fail "Could not read the entitlements of $app."
[ "$(/usr/libexec/PlistBuddy -c 'Print :com.apple.security.app-sandbox' "$entitlements" 2> /dev/null)" = "true" ] \
  || fail "$app is not sandboxed."
if grep -q 'temporary-exception' "$entitlements"; then
  fail "$app has a temporary-exception entitlement."
fi

appex="$app/Contents/PlugIns/KeryxShare.appex"
[ -d "$appex" ] || fail "The share extension is missing from the app."
appex_details="$(codesign -dv --verbose=4 "$appex" 2>&1)"
grep -q '^Authority=Apple Distribution' <<< "$appex_details" \
  || fail "$appex is not signed with an Apple Distribution certificate."
appex_entitlements="$work/appex-entitlements.plist"
codesign -d --entitlements - --xml "$appex" > "$appex_entitlements" 2> /dev/null \
  || fail "Could not read the entitlements of $appex."
[ "$(/usr/libexec/PlistBuddy -c 'Print :com.apple.security.app-sandbox' "$appex_entitlements" 2> /dev/null)" = "true" ] \
  || fail "$appex is not sandboxed."

# The app and its share extension hand links over through the App Group: both must carry it.
check_app_group() {
  local target="$1" entitlements
  entitlements="$work/entitlements-$(basename "$1").plist"
  codesign -d --entitlements - --xml "$target" > "$entitlements" 2> /dev/null \
    || fail "Could not read the entitlements of $target."
  grep -q '<string>group.works.merc.keryx</string>' "$entitlements" \
    || fail "$target lacks the App Group group.works.merc.keryx."
}
check_app_group "$app"
check_app_group "$appex"

version_in_app="$(plutil -extract CFBundleShortVersionString raw -o - "$app/Contents/Info.plist")"
build_in_app="$(plutil -extract CFBundleVersion raw -o - "$app/Contents/Info.plist")"
if [ "$version_in_app" != "$VERSION" ] || [ "$build_in_app" != "$BUILD_NUMBER" ]; then
  fail "The app says $version_in_app ($build_in_app), expected $VERSION ($BUILD_NUMBER)."
fi

# --- Validate, then upload. altool finds AuthKey_<id>.p8 through API_PRIVATE_KEYS_DIR. ---
altool_auth=(-t macos --apiKey "$ASC_KEY_ID" --apiIssuer "$ASC_ISSUER_ID")
echo "Validating Keryx $VERSION ($BUILD_NUMBER)..."
API_PRIVATE_KEYS_DIR="$ASC_KEY_DIR" xcrun altool --validate-app -f "$pkg" "${altool_auth[@]}" \
  || fail "App Store Connect rejected the build in validation (see altool's output above)."
echo "Uploading Keryx $VERSION ($BUILD_NUMBER)..."
API_PRIVATE_KEYS_DIR="$ASC_KEY_DIR" xcrun altool --upload-app -f "$pkg" "${altool_auth[@]}" \
  || fail "The upload to App Store Connect failed (see altool's output above)."
echo "Uploaded Keryx $VERSION ($BUILD_NUMBER)."
