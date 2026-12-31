# Gathering runtime evidence for evaluated items

Read by the main conversation when a hand-off of `evaluate-review` (8.5) or `evaluate-issue` (9.2)
has items awaiting evidence. The caller defines its **checkout-identity check**, its clean
**baseline**, the outcome each verdict leads to, and how it ends the URL; this file defines the
procedure in between. How a claim is observed is `.claude/etc/temporary-instrumentation.md`.

**Two ways to stop.** Every failure below is one of these. Both commit nothing, draft no reply, and
end the URL with the caller's label; never revert anything.

| Stop | Label | When |
| --- | --- | --- |
| **Tree not clean** | `Working tree not clean` | The tree is not what it was. Leave the changes as they are: they may be the user's edits, or a probe the agent left behind, which the user should inspect. Re-run once the tree is clean |
| **Checkout moved** | `Needs checkout alignment` | The branch, HEAD or its history is not, or cannot be shown to be, what it was |

## 1. Before gathering

1. Confirm `git status --porcelain` still matches the baseline (else **Tree not clean**), and run the
   checkout-identity check (else **Checkout moved**), so evidence is never gathered on another tree.
2. Check that the HEAD reflog has entries. When `git reflog show HEAD | wc -l` prints 0 (the reflog is
   disabled or missing), the run cannot prove that no branch round trip happens while gathering: say
   why and stop (**Checkout moved**).
3. Record the HEAD reflog digest and print it, so it stays in the transcript:

   ```bash
   git reflog show HEAD --date=raw --format='%H %gd %gs' | git hash-object --stdin
   ```

4. Create the first item's **marker file** at a fresh path in the session scratchpad
   (`touch "$marker"`) and print its path.

**One marker per item, each at a fresh path, never reused.** One shared marker would leave an earlier
item's probed files and directories, edited and restored, newer than it and not excluded in a later
item's check.

## 2. Gathering, item by item

Delegate gathering **and judging** each item's evidence to the `implementer` agent. The main
conversation never judges it: the calling skill does not pin that conversation's model. Pass:

- the item's claim, its Reasoning, and the evidence the evaluation recorded to observe;
- `.claude/etc/temporary-instrumentation.md`;
- this instruction: remove every probe, then return what was inserted and what was observed (any
  mock, what it replaced, and why it does not affect the conclusion), every path it created, edited
  or deleted (probes, reproducing tests), repo-relative, and a verdict — **confirms**, **refutes** or
  **neither**.

When a manual run is needed (`temporary-instrumentation.md` §1), the agent returns the steps; ask the
user for the result with `AskUserQuestion` and pass it back to the same agent with `SendMessage` for
the verdict.

Once the item's agent has returned its final verdict, and **before** §3's checks for this item, create
the next item's marker and print its path, when another item follows. An edit made between this item's
checks and the next item's gathering is then newer than the next marker, so no gap is left between
markers; this item's own probe edits, all made before its agent returned, are not.

## 3. Checks after each item

Run all three before the next item is gathered and before any verdict is applied.

1. **Status.** `git status --porcelain` is back to the baseline; else **Tree not clean**.
2. **Identity.** The checkout-identity check passes again, and the HEAD reflog digest, recomputed with
   §1's command, equals the recorded one; else **Checkout moved**. A manual run leaves time for a
   reset or a switch to another clean branch, which the status alone does not catch, and a round trip
   (switch away, run there, switch back) leaves the branch and HEAD unchanged but still appends reflog
   entries. It is a digest, not an entry count, because reflog expiry could remove as many entries as
   a round trip adds; with the digest, expiry only causes a safe stop.
3. **Modified files.** List the tracked files, and the directories holding tracked files, modified after
   this item's marker. Another process or session can edit a tracked file, run something and restore
   it, leaving the status, HEAD and the digest unchanged; a directory's mtime also catches a transient
   file created and deleted in it.

   ```bash
   git ls-files -z | MARKER="$marker" xargs -0 sh -c 'for f; do find "./$f" -prune -newer "$MARKER"; done' _
   git ls-files -z | xargs -0 sh -c 'for f; do case "$f" in */*) d=${f%/*};; *) d=.;; esac; printf "%s\0" "./$d"; done' _ | sort -zu | MARKER="$marker" xargs -0 sh -c 'for d; do find "$d" -prune -newer "$MARKER"; done' _
   ```

   `$marker` is this item's marker. It reaches `sh -c` through `MARKER`, never as a positional
   parameter, so the commands also survive being copied into a skill, whose loading replaces
   positional parameters. They print `./`-prefixed paths (the repository root as `./.`). Remove from
   the output only the paths this item's `implementer` reported and their parent directories (the
   root for a top-level file). If anything is left, stop (**Tree not clean**), naming those paths.

Only when all three pass, apply the verdicts as the caller says.

## 4. What the checks cannot see

- The digest sees only this checkout: a run the user makes in another one is not observed.
- A manual run's result is the user's own report, and edits the user makes during it are theirs.
- Another edit to a file the `implementer` itself probed cannot be told from its own.
- A transient file another process creates and deletes in a directory holding a path this item's
  `implementer` reported is missed. That directory is excluded, and the exclusion cannot be narrowed:
  the agent's own Edit/Write replaces a file atomically and bumps its directory's mtime.

Closing these needs filesystem event monitoring (no portable tool is installed by default) or an
isolated checkout. The latter is not adopted: a fresh worktree lacks the gitignored `local.properties`
(cloud API keys, `docs/build.md`) and `appleApp/Local.xcconfig`, so the evidence would describe a
different build.
