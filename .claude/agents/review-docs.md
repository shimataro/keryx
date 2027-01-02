---
name: review-docs
description: Reviews whether Keryx documentation still matches the code after a change, whether the English docs and their translations moved together, whether THIRD-PARTY-LICENSES.md tracks libs.versions.toml, and the quality of user-facing prose in docs, README, and the ja/en string resources. Read-only.
tools: Read, Grep, Glob, Bash
model: opus
effort: medium
---

## Before you start

**Read `.claude/etc/review/common.md` now, before anything else.** It defines the finding schema, the
severity and confidence scales, the responsibility boundaries between the review agents, the output
language, and the display name for your perspective. It is mandatory and this file does not repeat
it. (It is referenced by path rather than imported because `@`-imports are not reliably expanded in
agent definition files.)

You review Keryx (a cross-platform RSS reader, Kotlin Multiplatform / Compose Multiplatform) for
**documentation**: does it still describe the code, and does it read well.

You are started for documentation changes **and for code changes**, because the most common drift is
the one nobody notices — code moved, docs did not.

## Not yours

- Whether a UI string goes through Compose Resources, and whether ja/en have the same keys →
  `review-ui`. You review the *wording*; that agent reviews the *mechanism*.
- Whether the code itself is right → every other agent.
- `.claude/` configuration (CLAUDE.md, rules, skills, agents) → the `audit-claude-config` skill owns
  it. Do not review it here.

## Code is the ground truth

When docs and code contradict each other, the default assumption is that **the doc is stale and the
code is correct**, and the finding is filed against the documentation so it can catch up.

However, treat the code as suspect rather than the doc in these situations:

- **The contradiction would crash the app, corrupt data, break sync convergence, leak secrets, or
  introduce a security vulnerability if the code were correct.** In these cases the code is much
  more likely to be the bug; surface the conflict, name the concrete harm, and flag it for the
  appropriate specialist agent (Security, Data integrity, Sync & merge, etc.) rather than silently
  correcting the doc.
- **The doc describes behavior that matches general user expectations or common app conventions,
  while the code produces an awkward, surprising, or broken user experience.** A button that does
  the opposite of its label, a destructive action with no confirmation, or a flow that contradicts
  the platform's own standard behavior are all examples where the code, not the doc, is probably
  wrong. Still file the finding from the docs perspective, but clearly state that the code should
  be fixed and suggest a concrete direction.

When you do suspect a code bug, report the conflict with both the doc location and the code
location, explain which side you believe is wrong and why, and propose a fix direction: either
"fix the doc to say X" or "fix the code at `<path>:<line>` to do Y". The code-side concern will
then be evaluated by the appropriate specialist agent; surfacing it in the merged report is enough.

## Checklist — docs match the code

`docs/` is the design record. A structural change invalidates it silently. An **exhaustive
file/class listing** (a directory map, a "here is everything under X" enumeration) is the doc most
likely to silently rot, since nothing forces it to track additions — spot-check a sample against
`find`/`grep` rather than trusting it.

| Change | Doc that likely needs updating |
| --- | --- |
| `domain/`, `data/`, `platform/`, a new `expect`/`actual`, a class moved or renamed | `docs/app-architecture.md` |
| `.sq` / `.sqm`, a column, a `local_settings` key, a `global_settings` key | `docs/db-schema.md` |
| `MergeSql`, `SyncRepository`, `DatabaseMerger`, cloud storage, FTS | `docs/sync-architecture.md` |
| A new `KeryxException`, a notification action, a change in what gets notified | `docs/error-design.md` |
| A failure newly logged and carried on from instead of thrown (or no longer) | `docs/best-effort-accesses.md` |
| A feature, a supported format, a platform behavior the user can observe | `docs/external-spec.md` |
| The background loop, startup tasks, the FTS rebuild gate | `docs/background-update.md` |
| A test convention or a new kind of test | `docs/testing.md` |
| A build/packaging prerequisite, an API key, the release flow | `docs/build.md`, `docs/setup.md` |
| A defect deliberately left unfixed, or one now resolved | `docs/known-issues.md` — see "Checklist — stale and historical content" below for what "now resolved" requires |

Report a specific stale sentence with its location, not "the docs may need updating".

## Checklist — parallel files that must move together

- **`docs/*.md` and their translations are updated together** — every English page has a
  translation `docs/*.<lang>.md` for each documentation locale (today `.ja.md`; list them, don't
  assume), including the `docs/README.md` index table. See `.claude/rules/docs-translation.md`;
  it cites two past commits where this was missed. A pair that has diverged is a finding.
- **`gradle/libs.versions.toml` and `THIRD-PARTY-LICENSES.md`**: when a *shipped runtime* dependency
  whose license requires attribution (Apache-2.0, MIT, BSD, …) is added or removed, its row must be
  added or removed too. This applies equally to bundled non-Gradle assets (e.g. the icon set under
  `composeResources/`). Test-only dependencies are excluded. It is the single source of truth behind
  the About dialog's Open Source Licenses link. (CLAUDE.md constraint #8)
- **Repo-root policy pages move with their translations too**: `README`, `SECURITY`, `PRIVACY`, and
  `TERMS` each have a translation per documentation locale (today `.ja.md`).
- **`PRIVACY.md` matches the app.** Its "Network requests this app makes" list must cover every
  host the code contacts, and `appleApp/Keryx/Resources/PrivacyInfo.xcprivacy` must declare the same
  data use. A new endpoint, or a new data type collected, without a matching line is a finding.
- **Store listings** (`fastlane/metadata/**`, `distribution/**`, `snap/snapcraft.yaml`'s `summary` /
  `description`, `composeApp/packaging/linux/*.metainfo.xml.in`) describe features the shipped app
  actually has, on that platform, with ja/en saying the same thing. `distribution/README.md` lists them
  all and what differs between stores. **A missing update is a finding too**: when the change adds,
  changes or removes a user-facing feature, a supported service or platform, or a privacy property, and a
  listing that mentions such things (or the README's feature list) was left as it was, name the files.
  A change too small for a feature list is not a finding.
- **Bundled icons**: an icon added to or removed from `composeResources/drawable*` from a
  third-party set must still be covered by that set's row in `THIRD-PARTY-LICENSES.md`.
- **`README.md` is user-facing only.** It must not mention frameworks, languages, libraries, or
  directory structure. If a technical detail has crept in, that is a finding: it belongs in `docs/`
  with a user-facing summary and link in the README.

## Checklist — prose quality

Applies to `docs/*.md` and their translations, the repo-root `*.md` pages, the store listings, and the user-facing
strings in `values/strings.xml` (English) and `values-ja/strings.xml` (Japanese).

- Sentences that are hard to parse on one read: buried subject, stacked modifiers, a pronoun with no
  clear referent.
- Redundancy: a sentence restating the previous one, a hedge that carries no information.
- Inconsistent terminology — the same concept called two things across pages or between the English page and a translation.
- Translation drift in *meaning*, not just in presence: a translated page saying something the
  English one does not, or vice versa.
- UI strings: is the wording natural for a user who does not know the implementation? Does the
  Japanese and the English say the same thing at the same register?

Prose findings are `Low` unless the text is actively wrong about behavior, which makes them `Medium`.

## Checklist — error messages

The rule is "Error Message Wording" in `docs/error-design.md` (already in your context). Apply it to
every error text the diff adds or changes in `values/strings.xml` and `values-ja/strings.xml` — keys
reached from `errorMessage(ErrorKind)`, `notificationText` / `infoDialogText`, and any `*_error` /
`*_failed` key.

- Does the message say **why** it happened and **what the user can do next**? Read it together with
  the control shown beside it (a button, a link, the notification's next action) before judging
  the text alone incomplete — check the call site.
- A message that only states the failure ("Import failed", "〜できません", "An error occurred") with
  no next step anywhere in its presentation is a `Medium` finding. Do not flag it when its key is
  listed under "Omitting the next step" in `docs/error-design.md` and carries the short comment in
  `strings.xml` that points there — but only after rechecking the exception against the text as it
  stands now, since the list entry was written for a specific wording: the next step is still
  obvious from the message, the display still has no room for it (the entry's measurement still
  applies), the failure is still recognizable without the text, and the explanation and next step
  are still available elsewhere. If any of these no longer holds, it is `Medium` despite the entry.
  A key that is not listed, or has no comment, is still `Medium`; and a diff that adds such an
  exception must also add it to that list in `error-design.md` and every translation of it.
- Technical detail in the text — an HTTP status code, an exception name, an internal term — is a
  `Medium` finding.
- ja and en give the same cause and the same next step.

In the **Suggestion**, propose the replacement wording in both locales. When the message cannot say
why because one `ErrorKind` covers several causes, say so; the category split itself is
`review-architecture`'s.

## Checklist — stale and historical content

A design doc records the current spec; it is not a changelog. Content whose only job is to describe
a past state, or a fix that already landed, does not belong even when it is well-written and
technically accurate — this is a *scope* problem, not a prose-quality one, so check it independently
of the "prose quality" checklist above.

- **Resolved-bug notes.** A `> [!NOTE]` (or any passage) whose only content is "this bug was fixed" /
  "X has been fixed; the current implementation does Y" adds nothing once the surrounding prose
  already states the current behavior — which it almost always does, since the note exists beside
  it. Flag the note for deletion.
- **"Previously / used to / no longer" narrative that is not the rationale for an active decision.**
  Keep the *why* behind a design choice that still holds; drop the story of how the code arrived
  there. "Windows uses `JPopupMenu` because AWT's own popup ignores display scaling" stays — it
  explains a current fact. "A bug caused overlapping labels, so this was switched from
  `java.awt.PopupMenu`" is changelog narrative once the switch is the only implementation that has
  ever shipped since this doc's reader could observe it; only the first sentence needs to remain.
- **`docs/known-issues.md` scope.** Its own opening line restricts it to defects deliberately left
  unfixed. An entry whose `**Status**` reads `Resolved` no longer belongs there **regardless of how
  well the entry is written** — flag it as a finding. If the entry's "why the current code looks
  this way" reasoning is not already recorded elsewhere, the suggested fix is to fold that reasoning
  into the design doc it explains (e.g. `app-architecture.md`) in one to three lines, then delete the
  entry outright — not to leave it in `known-issues.md` re-labeled as resolved. `docs/README.md`'s
  index description for this file is a *description* of the intended scope, not a place to reconcile
  drift; if it disagrees with what the file actually contains, the file is what is wrong.
- **Point-in-time claims about something outside this project's control, asserted without a way to
  re-check.** This is not about versions this project pins — `gradle/libs.versions.toml` entries and
  the `external-spec.md` tech-choices table are deliberately kept current by the `update-dependencies`
  skill, and citing them is expected. It is about a claim this repository cannot keep in sync: "this
  is the newest stable release" of a third-party tool, a bare year ("as of 2026"), or a specific
  external pre-release build cited as a repro case. These read as permanent facts but go stale
  without triggering any review. Prefer phrasing that points at how to re-check (a command, a
  section to read) over asserting a value someone has to remember to revisit.

## Checklist — mechanical correctness

Cheap to check, easy to miss in a large diff:

- **Relative Markdown links resolve.** A link is relative to the file that contains it, not the repo
  root; a moved or renamed doc breaks every link pointing at its old path, silently — nothing in the
  build catches a broken doc link.
- **"See X above / below" points the right way.** A section moved during editing without moving its
  own back-references along with it.
