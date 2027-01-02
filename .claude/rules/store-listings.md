---
paths:
  - "fastlane/**"                            # F-Droid (also the source of Google Play's screenshots)
  - "distribution/**"                        # Google Play, App Store, and the overview of every store
  - "snap/snapcraft.yaml"                    # summary / description = Snap Store listing
  - "**/works.merc.keryx.metainfo.xml.in"    # Linux software centers (.deb)
---

# Rule: every store's listing moves together

`distribution/README.md` lists each store's source files, how a change reaches the store, when, and
what has to differ between stores. Read it before editing any of them.

- **Update every store the change concerns, in every locale the source has** — not only the file you
  opened. A feature missing from one listing is how the Snap Store came to lack Nextcloud after the
  others had it. Keep them in step with the feature list in `README.md` and its translations.
- **Describe what the build in that store does.** F-Droid has no Google Drive sync and no update
  check; App Store text names no other platform or store.
- **Check the length limits** (each directory's README) with `wc -m`, or `wc -c` where the limit is in
  bytes.
- **Screenshots**: retake them as the directory's README describes, never with the user's own data, and
  run `optipng -o7 -strip all` on every new PNG as the last step.
- **Don't touch `version:` in `snap/snapcraft.yaml`** or the `@…@` placeholders in the metainfo: the
  release build fills them in.
- **Say in the summary which stores need a manual update.** Editing these files changes only what
  F-Droid and the `.deb` show; the other stores are updated by hand.
