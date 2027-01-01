#!/bin/bash
# Checks a built Keryx.app (macOS or iOS) for the settings App Store upload and review depend on,
# so a later edit to project.yml or PrivacyInfo.xcprivacy cannot drop one silently. CI runs it on
# the iOS Simulator build and the macOS Release archive. See docs/build.md's "App Store submission
# materials" for why each one is there.
#
# Usage: verify-store-requirements.sh [--mac-app-store] <path to Keryx.app>
#
# --mac-app-store also checks that a macOS app carries no self-updater, which App Review does not
# allow (guideline 2.4.5(vii)). The entitlements are checked where the app is signed, since CI's
# archive is unsigned and has none to read.
set -euo pipefail

mac_app_store=false
if [ "${1:-}" = "--mac-app-store" ]; then
    mac_app_store=true
    shift
fi
if [ $# -ne 1 ] || [ ! -d "$1" ]; then
    echo "usage: $0 [--mac-app-store] <path to Keryx.app>" >&2
    exit 2
fi
app="$1"

# macOS bundles keep everything under Contents/; iOS bundles are flat.
if [ -d "$app/Contents" ]; then
    platform="macOS"
    info="$app/Contents/Info.plist"
    manifest="$app/Contents/Resources/PrivacyInfo.xcprivacy"
else
    platform="iOS"
    info="$app/Info.plist"
    manifest="$app/PrivacyInfo.xcprivacy"
fi

failures=0
fail() {
    echo "error: $1" >&2
    failures=$((failures + 1))
}

# Print a value from a plist, or nothing when the key path does not exist. plutil reports a missing
# key on stdout rather than stderr, so its output is used only when it succeeds.
plist_extract() {
    local format="$1" plist="$2" key="$3" out
    if out="$(plutil -extract "$key" "$format" -o - "$plist" 2>/dev/null)"; then
        printf '%s' "$out"
    fi
}
read_raw() { plist_extract raw "$1" "$2"; }
read_json() { plist_extract json "$1" "$2"; }

# Succeeds when the manifest declares the required-reason API `category` with `reason` among its
# reasons.
has_api_reason() {
    local manifest="$1" category="$2" reason="$3" count i reasons
    count="$(read_raw "$manifest" NSPrivacyAccessedAPITypes)"
    for ((i = 0; i < ${count:-0}; i++)); do
        [ "$(read_raw "$manifest" "NSPrivacyAccessedAPITypes.$i.NSPrivacyAccessedAPIType")" = "$category" ] ||
            continue
        reasons="$(read_json "$manifest" "NSPrivacyAccessedAPITypes.$i.NSPrivacyAccessedAPITypeReasons")"
        [[ "$reasons" == *"\"$reason\""* ]] && return 0
    done
    return 1
}

# Privacy manifest: no tracking, and every required-reason API category the bundle's binary uses
# declared with the reason Keryx uses it for (ITMS-91053). Reads the expected "category reason" lines
# from stdin.
check_manifest() {
    local manifest="$1" bundle="$2" category reason
    if [ ! -f "$manifest" ]; then
        fail "$platform: PrivacyInfo.xcprivacy is missing from the $bundle ($manifest)"
        cat >/dev/null
        return
    fi
    [ "$(read_raw "$manifest" NSPrivacyTracking)" = "false" ] ||
        fail "$platform: the $bundle's NSPrivacyTracking must be false"
    while read -r category reason; do
        has_api_reason "$manifest" "$category" "$reason" ||
            fail "$platform: the $bundle's PrivacyInfo.xcprivacy does not declare $category with reason $reason"
    done
}

check_manifest "$manifest" app <<'EXPECTED'
NSPrivacyAccessedAPICategoryUserDefaults CA92.1
NSPrivacyAccessedAPICategoryFileTimestamp C617.1
NSPrivacyAccessedAPICategoryDiskSpace E174.1
EXPECTED

# ATS: feeds the user subscribes to may be plain http://. These three keys must stay absent, since
# the presence of any one makes the OS ignore NSAllowsArbitraryLoads (iOS 10 / macOS 10.12 and later).
[ "$(read_raw "$info" NSAppTransportSecurity.NSAllowsArbitraryLoads)" = "true" ] ||
    fail "$platform: NSAppTransportSecurity.NSAllowsArbitraryLoads must be true"
for key in NSAllowsArbitraryLoadsInWebContent NSAllowsArbitraryLoadsForMedia NSAllowsLocalNetworking; do
    [ -z "$(read_raw "$info" "NSAppTransportSecurity.$key")" ] ||
        fail "$platform: NSAppTransportSecurity.$key must not be set"
done

# Export compliance: HTTPS and hashing only, so the per-upload question is answered here.
[ "$(read_raw "$info" ITSAppUsesNonExemptEncryption)" = "false" ] ||
    fail "$platform: ITSAppUsesNonExemptEncryption must be false"

# iPad multitasking needs all four orientations (ITMS-90474). Deliberately a copy of project.yml's
# list rather than read from it, so the check stays independent of what it checks.
if [ "$platform" = "iOS" ]; then
    ipad="$(read_json "$info" "UISupportedInterfaceOrientations~ipad")"
    for orientation in Portrait PortraitUpsideDown LandscapeLeft LandscapeRight; do
        case "$ipad" in
            *"\"UIInterfaceOrientation$orientation\""*) ;;
            *) fail "iOS: UISupportedInterfaceOrientations~ipad lacks UIInterfaceOrientation$orientation" ;;
        esac
    done
    [ -n "$(read_json "$info" "UISupportedInterfaceOrientations~iphone")" ] ||
        fail "iOS: UISupportedInterfaceOrientations~iphone is missing"
fi

# The share extension: embedded, with a privacy manifest of its own, and versioned with the app, which
# App Store Connect requires of every bundle an upload carries (ITMS-90473).
if [ "$platform" = "macOS" ]; then
    appex="$app/Contents/PlugIns/KeryxShare.appex"
    appex_info="$appex/Contents/Info.plist"
else
    appex="$app/PlugIns/KeryxShare.appex"
    appex_info="$appex/Info.plist"
fi
if [ ! -f "$appex_info" ]; then
    fail "$platform: the share extension is not embedded ($appex)"
else
    if [ "$platform" = "macOS" ]; then
        appex_manifest="$appex/Contents/Resources/PrivacyInfo.xcprivacy"
    else
        appex_manifest="$appex/PrivacyInfo.xcprivacy"
    fi
    # Its own binary compiles SharedLinkInbox.swift and links KeryxShared, as the app's does.
    check_manifest "$appex_manifest" "share extension" <<'EXPECTED'
NSPrivacyAccessedAPICategoryUserDefaults CA92.1
NSPrivacyAccessedAPICategoryFileTimestamp C617.1
NSPrivacyAccessedAPICategoryDiskSpace E174.1
EXPECTED
    [ "$(read_raw "$appex_info" CFBundleIdentifier)" = "works.merc.keryx.share" ] ||
        fail "$platform: the share extension's bundle identifier must be works.merc.keryx.share"
    [ "$(read_raw "$appex_info" NSExtension.NSExtensionPointIdentifier)" = "com.apple.share-services" ] ||
        fail "$platform: the share extension must be a com.apple.share-services extension"
    for key in CFBundleShortVersionString CFBundleVersion; do
        [ "$(read_raw "$appex_info" "$key")" = "$(read_raw "$info" "$key")" ] ||
            fail "$platform: the share extension's $key differs from the app's"
    done
    # It previews feeds as the app fetches them, plain http:// included: the same ATS keys as above.
    [ "$(read_raw "$appex_info" NSAppTransportSecurity.NSAllowsArbitraryLoads)" = "true" ] ||
        fail "$platform: the share extension's NSAppTransportSecurity.NSAllowsArbitraryLoads must be true"
    for key in NSAllowsArbitraryLoadsInWebContent NSAllowsArbitraryLoadsForMedia NSAllowsLocalNetworking; do
        [ -z "$(read_raw "$appex_info" "NSAppTransportSecurity.$key")" ] ||
            fail "$platform: the share extension's NSAppTransportSecurity.$key must not be set"
    done
fi

if [ "$mac_app_store" = "true" ]; then
    [ "$platform" = "macOS" ] || fail "--mac-app-store was given an iOS app"
    for key in SUFeedURL SUPublicEDKey SUEnableInstallerLauncherService; do
        [ -z "$(read_raw "$info" "$key")" ] || fail "$platform: Sparkle's $key must not be set"
    done
    [ ! -e "$app/Contents/Frameworks/Sparkle.framework" ] ||
        fail "$platform: Sparkle.framework must not be embedded"
fi

if [ "$failures" -gt 0 ]; then
    echo "$failures App Store requirement(s) missing from $app" >&2
    exit 1
fi
echo "$platform: App Store requirements present in $app"
