---
name: evaluate
description: Dispatch a GitHub URL to the matching evaluation skill — a PR review comment, review summary, or whole pull request goes to evaluate-review, an issue (or issue comment) goes to evaluate-issue — and hand the rest of the work, including the final output, entirely to that skill. Accepts multiple URLs. Invoke with /evaluate <url> [<url> ...].
---

# Evaluate

A thin entry point: it only decides which skill handles each URL. Everything after the dispatch —
evaluation, planning, fixes, commits, and the final output — belongs to the dispatched skill.

## Usage

> **Does not work in Plan Mode.** The skills it dispatches to write plan files, edit code and
> commit. Leave Plan Mode first (Shift+Tab), then run it. If Plan Mode is active when this skill
> starts, do nothing: say that it needs Plan Mode off, and stop. This does not apply to the Plan
> Mode the skill enters itself later to present its plan.

```text
/evaluate <github-url> [<github-url> ...]
```

## Steps

### Step 1 — Validate presence of argument(s)

First, if Plan Mode is active, stop as "Usage" says and dispatch nothing.

If no URL was passed, ask the user for one, then continue at Step 2 with it:

```text
Please provide a GitHub PR review, pull request, or issue URL.
Usage: /evaluate <github-url> [<github-url> ...]
```

### Step 2 — Classify every URL

Classify each URL (space-separated) before dispatching anything:

| Pattern | Dispatch to |
| --- | --- |
| `https://github.com/<owner>/<repo>/pull/<number>#discussion_r<id>` | `evaluate-review` |
| `https://github.com/<owner>/<repo>/pull/<number>#pullrequestreview-<id>` | `evaluate-review` |
| `https://github.com/<owner>/<repo>/pull/<number>` (no fragment) | `evaluate-review` |
| `https://github.com/<owner>/<repo>/issues/<number>` (optionally `#issuecomment-<id>`) | `evaluate-issue` |

In the three `pull` patterns, `/pull/<number>` may be followed by `/files` or `/changes` and/or
a query string; any other fragment does not match.

`owner` `[A-Za-z0-9-]+`, `repo` `[A-Za-z0-9._-]+`, `number` and `id` `[0-9]+`, each in full.
This is only routing; the dispatched skill performs its own full validation.

If **any** URL matches none of the patterns, dispatch nothing. Print one line per such URL, then
the guidance below, and end:

```text
Unsupported URL: <url>
Please specify a GitHub PR review link (.../pull/<number>#discussion_r<id> or #pullrequestreview-<id>), a pull request link (.../pull/<number>), or an issue link (.../issues/<number>).
```

### Step 3 — Dispatch

Keeping the order the URLs were given, split them into runs of consecutive URLs of the same type.
For each run, in order, invoke the target skill with the `Skill` tool, passing the run's URLs
(space-separated) as `args`, and let it finish before starting the next run. If a run ends with
the run outcome `Cancelled` (the user cancelled the whole evaluation), stop there: do not invoke
the `Skill` tool for any later run.

If a skill invoked earlier in this `/evaluate` — for an earlier run, or for a re-run its hand-off
asked for — created a feature branch with `/feature-branch` before its first commit
(`.claude/etc/per-item-commit.md` §4; record its name when it is created), put
`--run-feature-branch <branch>` before the URLs in `args` for every later `evaluate-issue`
invocation, so its checkout check does not count this `/evaluate`'s own commits on that branch as
unrelated work (`evaluate-issue` Usage). Pass no other branch: a PR branch an `evaluate-review`
run committed onto also carries the PR's own commits, which are unrelated work to an issue
whoever made them, so an issue URL evaluated there stops at `evaluate-issue` Step 3's
checkout-alignment hand-off, as it would without this `/evaluate`'s commits.

From the moment a skill is invoked, follow its instructions completely. Add no preface, summary
or output of your own: the dispatched skill's output is this skill's final output.
