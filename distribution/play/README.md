# Google Play store listing

This directory holds the **source copy of the Google Play store listing**
(<https://play.google.com/store/apps/details?id=works.merc.keryx>) — nothing here is
read by any build or workflow. After changing a file, copy-paste it into Play Console
by hand (Main store listing), or the live listing falls behind;
`.github/scripts/publish-play.sh`, the script `release.yml` and `publish-play.yml`
use to publish the AAB (see [`docs/build.md`](../../docs/build.md)'s "Publishing to
Google Play"), only uploads the binary and release notes, never store-listing
metadata.

## Layout

```text
listing/
├── en-US/
│   ├── title.txt               # ≤ 30 characters
│   ├── short-description.txt   # ≤ 80 characters
│   └── full-description.txt    # ≤ 4000 characters
└── ja-JP/
    └── (same three files)
```

Directory names match Play Console's own BCP-47 locale codes. Content is derived
from [`README.md`](../../README.md) / [`README.ja.md`](../../README.ja.md) and
[`PRIVACY.md`](../../PRIVACY.md) / [`PRIVACY.ja.md`](../../PRIVACY.ja.md) — keep
it in sync with those if the app's feature list or privacy claims change, the
same way [`docs-translation.md`](../../.claude/rules/docs-translation.md) keeps
`docs/*.md` and their translations in lockstep (this directory isn't covered by that
rule, since it lives outside `docs/`, but the same discipline applies: update
`en-US` and `ja-JP` together).

Screenshots have no copy of their own here: upload `1.png` to `3.png` of each locale from
[`fastlane/metadata/android/`](../../fastlane/README.md), which are taken from the `fdroid` flavor but show
nothing specific to it. The feature graphic is the same directory's `featureGraphic.png`, generated from
`design/google-play/feature-graphic/`.

Play strips Markdown — these files are plain text. A `•` bullet and blank lines
for paragraph breaks are as much formatting as the full description gets. Line
breaks are shown as they are, so keep each paragraph and each bullet on one line.
