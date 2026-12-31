---
name: tidy-known-issues
description: Tidy `docs/known-issues.md` and every translation of it (`docs/known-issues.*.md`) by cross-checking each entry against the current source — classify entries as removable (resolved / obsolete), incorrect (no longer matches the code), redundant (verbose or historical narrative), or now fixable (deferred work, or a constraint the architecture has since lifted). After one approval of the findings, the removable / incorrect / redundant entries are fixed and committed one entry at a time; the fixable ones get an implementation plan, refined with refine-plan and presented for approval, without implementing it. Invoke explicitly with /tidy-known-issues, or when asked to "tidy / clean up / refresh known-issues".
model: opus
effort: medium
---

# Tidy Known Issues

> This skill involves **high-accuracy judgments** — deciding that a defect is really gone, or
> that a recorded constraint no longer holds, from the code alone. Its frontmatter pins
> `model: opus` at `effort: medium` only for the turn in which the user types
> `/tidy-known-issues`: when Claude invokes the skill from a phrase, and in every later turn, the
> session's own model and effort apply. So the judgment does not rest on the pin: the
> investigation and classification (Step 1) and the plan for the fixable entries (Step 4) are
> delegated through the Agent tool with `model: "opus"` and `effort: "medium"`, to a
> general-purpose agent. The main conversation keeps the guard, the approval, applying the edits
> the agent returned, verifying and committing them.

`docs/known-issues.md` records defects deliberately left unfixed. Over time it collects entries that
were fixed, descriptions that no longer match the code, changelog narrative, and deferred defects
that a later architecture change has made fixable. This skill finds and resolves all four.

> **Does not work in Plan Mode.** It edits docs and commits. Leave Plan Mode first (Shift+Tab),
> then run it. If Plan Mode is active when this skill starts, do nothing: say that it needs Plan
> Mode off, and stop. This does not apply to the Plan Mode the skill enters itself later to
> present its plan.

## Translations

Never assume the translations are Japanese only. The locale set is **whatever
`ls docs/README.*.md` lists at the time of the run** (never the files a page happens to have); every
step that edits `known-issues.md` edits `docs/known-issues.<lang>.md` for every locale in that set
the same way, in the same item, and a missing one is a translation-parity finding. Likewise, when
another design doc is edited (a reason moved into it, a reference fixed), update its
`docs/<name>.<lang>.md` for every locale in the set.
This is `.claude/rules/docs-translation.md`.

## Step 0 — Guard

1. If Plan Mode is active, stop, as the note above says.
2. Run `git status --porcelain`. If it prints anything, warn and stop (`Working tree not clean`) —
   this clean state is the baseline of `.claude/etc/per-item-commit.md` §1. Also record, at that
   same point, `git branch --show-current` as the run's branch and `git rev-parse HEAD` as the
   run's baseline HEAD.
3. Read the criteria the classification uses:
   - the opening paragraphs of `docs/known-issues.md` — the **admission rule**: an entry needs an
     external root cause, or a fix that needs a redesign outside the scope of the change that found
     it; "it rarely happens" is never enough;
   - `.claude/CLAUDE.md` "Error handling and race conditions" and "Bug fixes";
   - `.claude/agents/review-docs.md` "Checklist — stale and historical content".

## Step 1 — Investigate (no doc changes)

**Delegated** (see the note at the top). Give the agent this step, "Translations" and Step 0.3's
criteria to read from this file, the Step 0 baseline, and the instruction to change no doc and
commit nothing. It returns, per entry: the category, the evidence, the planned action with the
**exact replacement text** for the English file and every translation (and for each design doc or
inbound reference the action touches), and what it could not settle. The agent cannot ask the
user: for a step that needs manual interaction it returns the steps, the main conversation asks
with `AskUserQuestion`, and the result goes back to the same agent with `SendMessage` for the
verdict. Once it returns, confirm `git status --porcelain` is still clean and `git rev-parse HEAD`
is still the baseline; if not, stop and report what differs without reverting it.

Read `docs/known-issues.md` and every translation. For each entry (`##` heading), cross-check every
identifier, file, function, commit, version and procedure it cites against the current source with
Grep/Read — never from memory. Classify it as exactly one of the categories below, and record the
evidence for the verdict (`file:line`, commit, version, or a run's output). A verdict without
evidence is not allowed.

| Category | Meaning | Examples |
| --- | --- | --- |
| **Removable** | The entry no longer describes an open defect | `**Status**` says resolved; the code that caused it no longer exists; the affected platform or build is gone |
| **Incorrect** | The entry is technically wrong now | an identifier, file, API or procedure that no longer matches the code; the code now uses a different approach; a stale re-check record |
| **Redundant** | The content is right but wordier than it needs to be | "previously / used to / no longer" narrative, repeated explanations, the same fact stated twice. Keep the *why* behind a decision that still holds; drop the story of how the code got there |
| **Fixable** | The defect can and should be fixed now | deferred because the change was large; a constraint lifted by a later architecture change; an external cause fixed upstream (and the fix still needs code here); an entry that fails the admission rule — its only real reason is rarity, which `.claude/CLAUDE.md` treats as a defect to fix |
| **Unconfirmed** | Neither the code nor an automated run can settle it | behavior that only shows on real hardware or a specific OS. Treat it like `.claude/etc/temporary-instrumentation.md` §2's "unconfirmed": never delete or rewrite on a guess |
| **No change** | The entry is accurate, concise and still belongs | — |

An entry can have several problems (e.g. incorrect *and* redundant); classify it under the most
consequential one (Fixable > Removable > Incorrect > Redundant) and list the rest in its planned
action, so one entry stays one item.

Also check:

1. **Re-check procedures.** For an entry with a "Re-checking after …" section, compare the versions
   recorded at its last re-check with the current ones (`gradle/libs.versions.toml`, the Xcode / iOS
   in use). If anything relevant changed, run the procedure now:
   - Mark every temporary change (removing an `@Ignore`, reverting a mitigation, taking out a
     workaround) per `.claude/etc/temporary-instrumentation.md` §3, remove it afterwards whatever the
     outcome, and confirm `git status --porcelain` is back to the Step 0 baseline before going on.
   - A step that needs manual interaction (a simulator gesture, real hardware): the user is given
     the steps and asked for the result, as above; if it cannot be run, the entry is **Unconfirmed**.
   - Fixed upstream → **Fixable** (removing the workaround and the entry is planned in Step 4).
     Still broken → **Incorrect** (update the re-check date and versions in Step 3).
2. **Template.** The entry has a `**Triage**` line (its translation's equivalent, e.g. `**区分**`), a
   `**Status**` line, and — when its cause is known — a "What a real fix would need" section. The
   triage labels must be ones the file's "Triage labels" table defines, in that table's order, each
   in backticks and separated by `, ` (in every translation too), and must still fit the entry (e.g.
   no `Re-check on each update` once the workaround is gone, no `Should fix before release` on an
   entry whose fix has been dropped). A missing, unknown, out-of-order, misformatted or
   no-longer-fitting label → **Incorrect**.
3. **Point-in-time external claims** with no way to re-check them ("the newest release is …", a bare
   year), per review-docs' checklist → **Incorrect** (rephrase to point at how to re-check).
4. **Translation parity.** Each listed translation has the same headings, order and tables as the
   English file, with nothing missing or translated from an older version.
5. **Inbound references.** For every entry to be deleted or renamed, find what points at it:

   ```bash
   grep -rn "known-issues" docs .claude shared composeApp androidApp androidGms appleApp testing
   ```

   plus a search for the heading text itself — code KDoc/comments, the other `docs/*.md` and all
   their translations, and the lists in `.claude/agents/review-ui.md` /
   `.claude/agents/review-concurrency.md` and the `ui-guidelines` skill, its `references/`
   included (e.g. the "Gaps and node count" section of `references/lists-and-panes.md`, which exists
   only for one entry's workaround).
6. **Where the reason goes.** If an entry to be deleted is the only record of *why* the current code
   looks the way it does, plan to fold that reason into the design doc it explains (e.g.
   `app-architecture.md` and all its translations) in one to three lines, as review-docs requires.
7. **Dangling references.** A comment or doc that cites `known-issues.md` for something no entry
   covers → **Incorrect**, fixed at the reference.

## Step 2 — Present the findings and get one approval

Output a table: number / entry heading / category / evidence / planned action / references affected.
Show **Unconfirmed** and **No change** entries in a separate table, with what was checked.

Ask for approval once with `AskUserQuestion` (the user can exclude numbers through "Other"). This is
the one-time run confirmation of `.claude/etc/per-item-commit.md` §1, covering Step 3's commits and
Step 4's planning. If the user rejects it, change nothing and go to Step 5.

## Step 3 — Apply Removable / Incorrect / Redundant, one entry per commit

For each approved entry, in table order (one item's failure never stops the rest, except a run-ending stop of `.claude/etc/per-item-commit.md` §4 ("Run-ending stops"), which ends the run and is reported in Step 5 with the items it left unprocessed):

1. Edit `docs/known-issues.md` and every listed translation identically, using the replacement text
   Step 1 returned (if it no longer fits, or a check below fails for its wording, send it back to
   that agent rather than rewording it here):
   - **Removable** — delete the whole entry. In the same item, move its reason into the design doc
     (Step 1-6) and fix every inbound reference (Step 1-5): drop or rewrite the "see known-issues"
     wording, and update the lists in agents and skills.
   - **Incorrect** — correct it to match the current code.
   - **Redundant** — cut it down to the current state; keep the reason behind decisions that hold.
   - A changed heading also updates every reference that quotes it.
2. Verify, after every edit:
   - **Links resolve, fragments included.** Every link with a `#fragment` into a file this item
     edited (`docs/known-issues.md`, its translations, any design doc it edited) — collected from
     Step 1-5's inbound-reference scope — matches an anchor the *edited* file actually generates:
     GitHub's slug rule (start from the heading's rendered text — Markdown formatting removed,
     leaving only its contents: emphasis `_`/`*` and backticks gone, a link reduced to its text —
     then lowercase, punctuation other than `-` and `_` dropped, each space to a hyphen:
     `pull-to-refresh` stays `pull-to-refresh`, `_WebView_ freeze` becomes `webview-freeze`, and
     `` `SQLITE_BUSY` `` becomes `sqlite_busy`), with repeated slugs numbered `-1`, `-2`,
     … in order of appearance. Deleting or renaming an earlier heading shifts those suffixes
     (`### Symptom` repeats throughout the file), so check that each link still lands on the heading
     it meant — a `#…-1` that now names a different heading is broken too — and
     update a link whose target moved to its new anchor in the same item.
   - **Only when the entry was deleted or its heading changed**, nothing still carries the old
     heading: no line in `docs/known-issues.md` or a translation equals it exactly
     (`grep -Fx "## <old heading>"`), and no reference quotes it whole (closed by its quotes or
     backticks). Match exactly, never as a substring: a new heading that extends the old one
     (`WebView freeze` → `WebView freeze on macOS`) is not a leftover, and an edit that keeps its
     heading keeps it.

   If the item touched anything outside `docs/` and `.claude/` (a code comment), also run the tests
   `.claude/etc/per-item-commit.md` §2 requires for those files.
3. On failure, revert per `.claude/etc/per-item-commit.md` §3 and record why. On success, commit per
   §4 — one commit, Conventional Commits, e.g. `docs(known-issues): remove resolved <topic> entry`.
   On a `v*` branch, §4 runs `/feature-branch` before the first commit.

After the last item, dispatch the `review-docs` agent directly (as `refactor` and `perf-tune` do)
over this run's commits. Fix each finding it reports the same way, one commit per finding
(the Step 1 agent writes the replacement text).

## Step 4 — Plan the Fixable entries

If at least one approved entry is **Fixable**:

1. **Before entering Plan Mode** — a subagent inherits it and could not write the file — delegate
   writing the plan to the Step 1 agent with `SendMessage` (or a new one pinned the same way, given
   its findings), to `~/.claude/plans/tidy-known-issues-<YYYY-MM-DD>.md`:
   - **Context** — which entries, and why each is fixable now.
   - **One section per entry** — files to modify; the changes; deleting the entry from
     `docs/known-issues.md` and every translation and fixing its inbound references; moving its
     reason into the design doc (all translations) where Step 1-6 applies; tests per `.claude/CLAUDE.md`
     constraint #7 and `docs/testing.md` (a race fix is tested by forcing the interleaving). Note
     when another skill fits an entry better (`perf-tune` for performance work, say).
   - **Verification** and **Commit Strategy** (one commit per entry).
2. Have the same agent apply the `refine-plan` skill to the plan file. Ask the user any question it
   returns with `AskUserQuestion` and pass the answer back with `SendMessage`, until it reports
   convergence. Then call `EnterPlanMode` and `ExitPlanMode` to present the refined plan.
3. **Do not implement**, even once the plan is approved: that approval is not an instruction to start.
   Say the plan is ready and that implementation starts when the user asks for it.

## Step 5 — Closing summary

A table of number / entry / category / outcome — the commit SHA; not addressed, with the reason
(excluded by the user, verification failed, disproved); unconfirmed, with what was checked;
stopped, with the run-ending stop and, for the entry it stopped on, whether its changes are
committed or left uncommitted (`.claude/etc/per-item-commit.md` §4); not processed because the
run stopped; or planned. Add "Apple targets not verified locally" where `.claude/etc/per-item-commit.md` §2 calls
for it.
