# Store listings

Where each store's listing comes from, and how a change to it reaches the store. Update every row a
change concerns, in both locales, in the same change as the feature itself.

| Store | Source in this repository | How it reaches the store | When |
| --- | --- | --- | --- |
| F-Droid | [`fastlane/metadata/android/`](../fastlane/README.md) | Automatically: F-Droid reads it from the release tag | With the next stable release |
| Google Play | [`distribution/play/listing/`](play/README.md); screenshots `1.png` to `3.png` and `featureGraphic.png` from `fastlane/` | By hand: Play Console ▸ Main store listing | After the release is live |
| App Store, Mac App Store | [`distribution/app-store/`](app-store/README.md) (`listing/`, `screenshots/`) | By hand: App Store Connect, on both the iOS and the macOS version page | Before the version is submitted for review |
| Snap Store | `summary` and `description` in [`snap/snapcraft.yaml`](../snap/snapcraft.yaml) (English only) | By hand: the snap's Listing page on snapcraft.io | After the release is live |
| Linux software centers (`.deb`) | [`works.merc.keryx.metainfo.xml.in`](../composeApp/packaging/linux/works.merc.keryx.metainfo.xml.in) | Automatically: shipped inside the package | With the next release |

The feature list in [`README.md`](../README.md) / [`README.ja.md`](../README.ja.md) is what the listings are
derived from, and the privacy claims come from [`PRIVACY.md`](../PRIVACY.md) / [`PRIVACY.ja.md`](../PRIVACY.ja.md).

**App Store order:** `publish-app-store.yml` submits for review by default. Replace the text and screenshots in App Store
Connect first, on the platform's editable version. App Store Connect allows one per platform, so create a version
only when there is none; one left from a rejection is used as it is. Then run the workflow, which uses that
version and renames it if its number differs.

## What differs between stores

- **F-Droid** has no Google Drive sync and no update check of its own. Say so; never list Google Drive as supported.
- **App Store** text names no other platform, store or download source, and its keywords no third-party brand.
- **Google Play** says that Google Drive needs Google Play services.
- **Snap Store** accepts Markdown in the description. The others are plain text.
- **Every store:** write "Microsoft OneDrive" the first time a text names it (Microsoft's trademark guidelines; see
  the brand-name notes in [`app-store/README.md`](app-store/README.md)).
- Length limits are in each directory's README. The Snap `summary` is limited to 78 characters.
