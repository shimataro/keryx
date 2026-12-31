# Applying approved items one commit each

Read by any skill that applies a user-approved list of changes — review fixes, performance items,
refactor batches — and commits each one on its own. The caller decides **what an item is**, which
tests it must keep green, and any extra checks; this file defines **how** each item is approved,
verified, reverted and committed.

## 1. Approval and branch

- The caller's approval gate is the **one-time run confirmation**: every approved item proceeds
  through apply → verify → commit with no further per-item approval. This is what satisfies the
  repo's "don't commit unless asked" convention.
- Before the run's first commit, if the current branch is a version branch (`v*`), §4 moves the
  work onto a feature branch with `/feature-branch`.
- The tree must have no uncommitted changes when the first item starts — `git status --porcelain`
  prints nothing, untracked files included; that clean state is the **baseline** §3 returns to.
  The caller says where it checked.
- The caller records the branch current when it takes the clean baseline as the **run's branch**,
  and the HEAD current then as the **run's baseline HEAD**; §4 checks both before every commit.

## 2. Verify

If the caller re-measures this item with temporary instrumentation, do that first, then remove it
per `.claude/etc/temporary-instrumentation.md` §3–§4 **whatever the outcome**, before running the
tests below — they must run on the item's change alone.

Run the caller's tests for the item. In addition, the JVM build never compiles the Apple code, so
when an item touches:

- `shared/src/commonMain` (including `sqldelight/`), `shared/src/commonTest`, `shared/src/apple*`,
  `shared/src/macos*`, `shared/src/ios*`, `testing/src/commonMain`, or the build scripts that
  configure those compilations (`shared/build.gradle.kts`, `testing/build.gradle.kts`,
  `gradle/libs.versions.toml`), also run
  `./gradlew :shared:macosArm64Test :shared:iosSimulatorArm64Test` — these source sets compile for
  both Kotlin/Native targets and `commonTest` runs natively on both (with the `testing/` fakes it
  depends on), while `macosMain` and `iosMain` hold separate actuals, so a change can break one
  target while the other still passes;
- `appleApp/`, also run
  `(./gradlew :shared:assembleKeryxSharedReleaseXCFramework :composeApp:generateStringCatalog && cd appleApp && xcodegen generate && xcodebuild -scheme Keryx -destination 'platform=macOS' test)`
  — in a subshell, so later commands still run from the repo root. The Gradle step comes first
  because `xcodegen generate` and Xcode's build planning both need its outputs, which a fresh
  checkout lacks (`docs/build.md`). The `.xcodeproj` is a
  gitignored artifact that XcodeGen writes with every source file listed, so one left over from an
  earlier generate can miss a `project.yml` change or an added, removed or renamed file and still
  pass.

Off a Mac, an item touching an Apple-only source set (`apple*`, `macos*`, `ios*`) or `appleApp/`
cannot be verified: treat it as failed (§3), not as passed. An item touching only `commonMain` /
`commonTest`, `testing/src/commonMain` or those build scripts is judged on the caller's tests there, and the caller's closing summary records
"Apple targets not verified locally" for it (CI runs the Apple tests on every push).

## 3. Revert on failure

When the item fails verification and the caller's own retry (if any) cannot fix it:

1. Make sure no temporary instrumentation remains (the marker check in
   `.claude/etc/temporary-instrumentation.md` §3 prints nothing).
2. Confirm via `git status` / `git diff` that only this item's changes are present, so the revert
   cannot destroy other work in the same file.
3. **Revert that one item** — `git restore -- <files>` for the tracked files it changed, and delete
   any untracked file it created — and confirm `git status --porcelain` is back to the baseline,
   so nothing of it reaches the next item.
4. Make **no commit** for it. Record the reason for the caller's closing summary and move on to
   the next item — one item's failure never stops the rest (the one exception is one of §4's
   run-ending stops, which ends the run).

## 4. Commit

**Run-ending stops.** Each of these makes no further commit and ends the run; every caller
enumerates its outcomes from this list, so a stop added here is added to each caller's result
labels and report too:

- step 2's branch check or HEAD check fails (the item's changes stay uncommitted);
- step 5's `git commit-tree` fails — signing with no usable key is the common case (the item's
  changes stay staged, uncommitted);
- step 5's compare-and-swap (`git update-ref`) fails (the item's changes stay staged,
  uncommitted);
- step 5's staged diff is empty (nothing of the item was staged);
- step 5's staged diff holds changes beyond the item's (they stay staged, uncommitted);
- step 5's post-update branch or HEAD check fails (the item is committed; its containment
  check decides whether the report may say it landed on the confirmed branch).

1. Review `git status --porcelain` / `git diff`, then run the marker check from
   `.claude/etc/temporary-instrumentation.md` §3 and confirm it prints nothing **before staging
   anything**.
2. Confirm the branch this run commits on: the run's branch (§1) until the feature-branch step
   creates a branch, and that created feature branch alone from then on — once it exists, the run's
   original branch is rejected even when its HEAD matches the expected SHA (another process can
   advance the original version branch to the run's commit and check it out, which would otherwise
   pass both this check and the HEAD check and put the next commit on the version branch). Also
   confirm `git rev-parse HEAD` equals the run's expected SHA: before the run's first commit, the
   baseline HEAD §1 records (each caller's hand-off already carries it — `perf-tune`'s and
   `refactor`'s `BASE_SHA`, `evaluate-review`'s / `evaluate-issue`'s evaluated HEAD — and
   `tidy-known-issues` records it in its Step 0); after that,
   the SHA of the run's previous commit. If either check fails, make no commit
   for this item and **end the run**: the caller applies no further item, since every later commit
   would fail the same check. Leave this item's changes uncommitted — reverting them would throw
   away verified, approved work — and record the mismatch (for the branch, the expected and the
   current branch; for HEAD, the expected and the actual SHA) and the items left unprocessed for
   the caller's closing summary; what to do with the uncommitted changes is the user's decision.
3. If this is the run's first commit and the current branch is a version branch (`v*`), run
   `/feature-branch` now, with this item's changes still uncommitted. The skill infers the branch
   name from those changes, which do not exist yet at the start of the run; `git switch -c` carries
   them onto the new branch. Do not run it before the first item has been applied and verified.
   This step is compatible with step 2's HEAD check: creating a branch does not move HEAD, so the
   expected SHA holds across it. It also replaces step 2's branch confirmation for this item's
   commit: the branch this item commits on (step 5's `<confirmed-branch>`) is the feature branch
   just created, not the run's original branch step 2 confirmed, and the feature branch still
   points at the expected SHA, so step 5's compare-and-swap old value is unchanged. From the next
   item on, step 2's rule names this branch alone.
4. Stage **only the files, and only the hunks, belonging to this item** (including anything the
   caller says rides along, such as a doc fix). Verify the staged diff contains nothing beyond
   this item, so an unrelated edit or residue from an earlier item's revert never rides along.
5. Create **exactly one commit** in the repo's Conventional Commits style — on the branch this
   item commits on (step 2's confirmation, or the feature branch step 3 created where step 3 ran)
   — and on no other. A plain `git commit` lands on whatever branch the checkout names at
   that moment, and another process can switch it between step 2 and the commit — to the original
   version branch, which can hold the expected SHA (a switch between branches at the same commit
   carries the staged changes along, so nothing fails). Build the commit object from the staged
   index without moving any ref, then advance the confirmed branch with `git update-ref`'s
   compare-and-swap, which updates the ref only while it still points at the SHA step 2 confirmed.
   `<expected-sha>` below is that value — the run's baseline HEAD, or since the run's first commit
   the SHA of the run's previous commit, the value step 2 compared `git rev-parse HEAD` against;
   never re-read HEAD at commit time, since reading it again after the check is the gap being
   closed. This takes two separate Bash calls, with the diff judged between them, so nothing is
   committed before that judgement can stop it. First, inspect:

   ```bash
   tree="$(git write-tree)"
   printf 'tree: %s\n' "$tree"
   git diff --quiet --ignore-submodules=none "<expected-sha>^{tree}" "$tree" && { echo "staged diff is empty — end the run" >&2; exit 1; }
   git diff --ignore-submodules=none "<expected-sha>^{tree}" "$tree"   # must show this item's changes, and nothing else
   ```

   Both diffs pass `--ignore-submodules=none`: porcelain `git diff` honors `diff.ignoreSubmodules` and
   a committed `.gitmodules` `ignore` setting, which would hide a staged submodule change from the
   empty and unrelated-changes checks.

   `write-tree` snapshots the index first, and the commit below is built from the tree it printed,
   so the diff judges exactly the tree the commit will carry — another process's switch to a
   different commit re-bases the index and would otherwise ride into the commit as its content. If
   that block ended on the empty check (nothing of the item was staged — the "nothing to commit" a
   plain `git commit` refuses), or its diff shows anything beyond this item's changes, make no
   commit for this item and **end the run** as step 2 prescribes, leaving the staged changes in
   place. Only when the diff shows exactly this item's changes, commit — writing the `tree:` SHA
   the first block printed into the command as `<tree>`, as `<expected-sha>` is written. Never run
   `git write-tree` again here: a later snapshot would take an index that may have changed since
   the diff was judged.

   ```bash
   sign_args=()
   [ "$(git config --bool commit.gpgsign 2>/dev/null || echo false)" = "true" ] && sign_args=(-S)
   commit="$(git commit-tree "<tree>" -p "<expected-sha>" ${sign_args[@]+"${sign_args[@]}"} -m "<subject>")" \
     || { echo "commit-tree failed — end the run as step 2 prescribes, leaving the staged changes in place" >&2; exit 1; }
   git update-ref "refs/heads/<confirmed-branch>" "$commit" "<expected-sha>"
   ```

   If `git commit-tree` fails — signing with no usable signing key is the common case (`-S` was
   passed because `commit.gpgsign` enables signing, but signing fails) — or `git update-ref` fails
   because the confirmed branch no longer points at `<expected-sha>` — advanced, reset or deleted
   by another process; the message names the value it found — make no commit for this item and
   **end the run** as step 2 prescribes, leaving the staged changes in place; a commit object that
   was created (the update-ref case) stays unreferenced and harmless. When the checks pass, the
   update lands the commit on the confirmed branch whatever the checkout shows: switched to
   another branch at the
   same commit, the commit is not lost. But the run must not continue on a checkout it can no
   longer commit from: right after `git update-ref` succeeds, confirm `git branch --show-current`
   still names the branch this item commits on — step 2's confirmation, or the feature branch
   step 3 created where step 3 ran (a detached HEAD names nothing and fails the check) — and
   confirm `git rev-parse HEAD` still equals the commit just created. The HEAD check's window is
   between the commit and this check: another process can commit on the confirmed branch in that
   window, which the branch name alone does not reveal (a commit there between step 2 and the
   commit is already caught by the failed compare-and-swap). If either check fails — another
   process switched the checkout between step 2 and this check, committed on the confirmed
   branch between the commit and this check, or reset or deleted the confirmed branch between
   the commit and this check so it no longer contains the commit — end the run as step 2
   prescribes (this item's
   changes are committed, not left uncommitted: for a branch mismatch, record the branch the run
   commits on and the one the checkout names; for a HEAD mismatch, the expected commit and the
   actual HEAD; either way, the items left unprocessed), before the next item is applied and
   verified on a checkout — or a HEAD — the run can no longer commit from. When either
   post-update check stops the run, confirm the commit is still contained in the confirmed
   branch before the report says it landed there: run
   `git merge-base --is-ancestor <commit> refs/heads/<confirmed-branch>` — an error (a deleted
   branch produces one) counts as not contained. Only when the commit is still contained may
   the report say it landed on the confirmed branch; when it is not, report the commit's SHA
   and the branch's state as two separate facts and do not say it is included. The block passes
   `-S` only when `commit.gpgsign` enables signing — `commit-tree` is plumbing and ignores the
   signing config a plain `git commit` honors, so the block reads the setting itself; `-S` with
   no signing key available fails the commit, which is the failure the list above ends the run
   on. The
   message is a single-line subject (`<type>(<scope>): <subject>`) with no body; the only
   addition allowed is the attribution trailer that the harness or the user's instructions
   require (a second `-m` after the subject's, which inserts the blank line). Never batch
   several items into one commit, never amend a commit made earlier in the same run, and never
   push.

## 5. Reporting a run that a stop ended

For a caller that closes with a review of the accumulated diff and a report (`perf-tune`,
`refactor`). It applies after **every** run-ending stop of §4. "Item" is the caller's unit.

**What to review.** Instead of the one accumulated range, review two targets, labelled, and give each
specialist both:

- **(a) The committed items** — `git diff "$BASE_SHA" <last committed sha>`, the last `Committed <sha>`
  of this run; skipped when none was committed.
- **(b) The retained uncommitted item** — two labelled sources, `git diff --cached` (staged: the index
  against the current HEAD) and `git diff` (unstaged: the working tree against the index), so a staged
  change whose working-tree copy was reverted afterwards is still reviewed, plus the untracked (`??`)
  files `git status --porcelain` lists. Note that neither is shown against the last committed item.

| Stop (§4) | What (b) holds |
| --- | --- |
| Step 2's branch or HEAD check; step 5's failed `git commit-tree`, failed compare-and-swap, or staged diff holding unrelated changes | The item's changes, uncommitted |
| Step 5's empty staged diff | Only what the working tree still holds of the item. When all sources show nothing, nothing of it remains to review; the report still says that nothing of it was staged |
| Step 5's post-update branch or HEAD check | Usually nothing: the item is committed, and is (a)'s last one when the containment check finds its commit on the confirmed branch. The checkout can still hold its changes, since another process can switch to another branch at the same commit before `update-ref`, carrying the staged changes along. Check `git status --porcelain` |

**What to report.** Always: the items left unprocessed, which diff ranges the review covered, and what
`git status --porcelain` shows in the checkout. Then, by stop:

- **Step 2, or step 5 before the commit**: the expected and the current branch, the expected SHA and
  the checkout's actual HEAD (`git rev-parse HEAD`), and the item left uncommitted. In addition:
  - failed compare-and-swap: the value the confirmed branch held, which the `update-ref` failure
    message names — as that branch's ref value, not as the checkout's HEAD (the checkout may have
    switched to another branch before the failure);
  - failed `git commit-tree`: its error output (no usable signing key, say), and that the item's
    changes are still staged;
  - empty staged diff: that nothing of the item was staged (its edits may still be in the working
    tree, unstaged);
  - unrelated changes: what the staged diff held beyond the item's changes.
- **Step 5's post-update check**: the stopped item's `Committed <sha>`, and the mismatch — the branch
  the run commits on and the one the checkout names, or the expected commit and the actual HEAD. Say
  that the commit landed on the confirmed branch only if the containment check still finds it there;
  otherwise report the commit's SHA and the branch's state as two separate facts. Report any
  uncommitted residue of the item in the checkout as such, apart from the committed item.
