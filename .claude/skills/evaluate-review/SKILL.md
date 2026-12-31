---
name: evaluate-review
description: Evaluate the unresolved review feedback of a GitHub pull request — a review comment, a review summary, or every unresolved review thread of a whole PR (the comments not yet answered in each) — for technical validity. Already-resolved threads are skipped. Each unresolved finding is evaluated on its own; the ones needing a change go into one implementation plan for user approval, and once approved each is fixed, verified and committed independently. Accepts multiple URLs, processed one at a time in the order given. At the end it offers to post the drafted thread replies — now with reply-review, or once the fixes are pushed. Invoke with /evaluate-review <url> [<url> ...].
model: opus
effort: medium
context: fork
---

# Evaluate Review

> This skill involves **high-accuracy judgments** — deciding whether a reviewer's claim is
> actually correct against this codebase, and committing fixes for the ones that are.
> It runs in a forked subagent context, whose frontmatter pins `model: opus` at `effort: medium`
> for the fork phase — the evaluation and planning, this workflow's judgment-heavy half. The
> post-approval steps run in the main conversation on the session's model, which this
> frontmatter does not pin; their precision is carried by the opus-pinned `implementer` and
> `test-writer` agents the hand-off dispatches — including gathering and judging runtime evidence
> and any re-measurement, which `implementer` does — by the agent it pins to opus to run
> `refine-plan` before plan approval (8.5), and by the opus-pinned agent 8.8 delegates its
> recheck judgments to (whether a fix is still intact, whether a reason rests on something not
> existing) before it posts replies.
>
> **Two-phase workflow.** `context: fork` removes `AskUserQuestion`, `EnterPlanMode` and
> `ExitPlanMode` from this subagent, so the fork phase is **read-only / non-interactive**: it
> validates URLs, fetches the review, gathers thread and code context, evaluates every item,
> produces the summary table, detail blocks, drafted replies, a plan file and a hand-off, then
> returns all of that as one report. **User decisions, runtime evidence (Step 7, gathered and
> judged by `implementer`), plan approval and implementation happen in the main conversation**
> after it receives the report, following the hand-off instructions at the end of the fork's
> output. Last of all, once every URL of the invocation is finished, the main conversation runs
> 8.8 (offer to post replies) — however each URL ended, so the fork's report always closes by
> saying so.

Evaluate a GitHub pull request's unresolved review feedback — a single review comment, a review
summary, or every unresolved review thread of the whole PR — for technical validity, then act on
it: each URL is broken into **items** (Step 4), every item is evaluated on its own, and the ones
needing a change are planned, approved once, then fixed, verified and committed one commit per
item (Step 8). Only unresolved review threads are evaluated: an already-resolved `#discussion_r…`
thread is skipped, a `#pullrequestreview-…` URL drops the line comments in resolved threads but
still evaluates the review body, and a plain PR URL evaluates each unresolved thread's comments
not yet answered by the user (its pending comments) and no review bodies.

## Usage

> **Does not work in Plan Mode.** It writes a plan file, edits code and commits. Leave Plan Mode
> first (Shift+Tab), then run it. If Plan Mode is active when this skill starts, do nothing: say
> that it needs Plan Mode off, and stop. The forked run inherits Plan Mode, so it makes this check
> itself. This does not apply to the Plan Mode the skill enters itself later to present its plan.

```text
/evaluate-review <github-pr-feedback-url> [<github-pr-feedback-url> ...]
/evaluate-review --continue-unaligned <github-pr-feedback-url> [<github-pr-feedback-url> ...]
```

Examples:

```text
/evaluate-review https://github.com/shimataro/keryx/pull/3
/evaluate-review https://github.com/shimataro/keryx/pull/3#discussion_r3618156689
/evaluate-review --continue-unaligned https://github.com/shimataro/keryx/pull/3#pullrequestreview-2183723456
```

A plain PR URL evaluates every unresolved review thread's comments posted after your last reply
in it (a thread you answered last is skipped); the two anchored forms evaluate one
comment or one review summary (the body always, its line comments only where unresolved).

The optional `--continue-unaligned` flag is used when the main conversation has decided to run
the evaluation on the current checkout despite a checkout-alignment warning recorded by Step 3.
It is stripped before URL validation and honored only by Step 3, which skips the alignment checks
for this run and reports which check was skipped. It covers **every URL of the invocation it is
given to**, so the main conversation passes it only with the URL(s) whose skipped check it
approved (Step 3.3).

## Outcomes

Every place that reports a result uses only these labels — plus the suffix
` (Apple targets not verified locally)` on `Committed <sha>` when `.claude/etc/per-item-commit.md`
§2 calls for it, and the suffix ` (relies on <sha>[, <sha>…])` on `Committed <sha>`, naming the
other commits of this run that hold shared parts an item with **Relies on** did not make itself
(recorded by 8.5): every SHA it names is checked like the outcome's own before a reply claims the
point addressed (8.8, `reply-review`). An item that made every shared part itself, or whose
outcome's SHA is the only commit holding them, gets none.

| Scope | Label | When |
| --- | --- | --- |
| Item | `Committed <sha>` | Fixed, verified and committed (8.6), covered by an item committed as `<sha>` (Step 7, 8.5), or with no change of its own left to make because what it relies on was committed as `<sha>` (8.5) |
| Item | `No action needed` | Invalid, valid but needing no code change, refuted or left unconfirmed by the evidence gathered at 8.5 (Step 7), an Invalid item the evidence confirmed that the user chose not to adopt (8.5), or a review body covered by the line comments (Step 7) |
| Item | `Verification failed: <reason>` | Fix reverted after verification failed (8.6) |
| Item | `Branch mismatch` | At its commit the current branch was not the run's branch or HEAD was not the run's expected SHA (§4 step 2), or §4 step 5's compare-and-swap failed, so the run stopped with this item's changes left uncommitted (`.claude/etc/per-item-commit.md` §4 step 2 or step 5; 8.6) |
| Item | `Staged diff empty` | §4 step 5's staged diff held nothing at all, so nothing of this item was staged; the run stopped with nothing of it committed (`.claude/etc/per-item-commit.md` §4 step 5; 8.6) |
| Item | `Staged diff has unrelated changes` | §4 step 5's staged diff held changes beyond this item's, so the run stopped with this item's changes left uncommitted among them (`.claude/etc/per-item-commit.md` §4 step 5; 8.6) |
| Item | `Commit failed: <reason>` | §4 step 5's `git commit-tree` failed (no usable signing key, say), so the run stopped with this item's changes left staged and uncommitted; `<reason>` summarizes the command's error (`.claude/etc/per-item-commit.md` §4 step 5; 8.6) |
| Item | `Commit not on branch <sha>` | Its commit was created and verified, but the confirmed branch no longer contains it at the post-update check — another process reset or deleted the branch after `update-ref` succeeded (`.claude/etc/per-item-commit.md` §4 step 5; 8.6) |
| Item | `Not processed: run stopped` | A Fix & commit item left unapplied after the run stopped on a `Branch mismatch` (a §4 step 2 mismatch or a failed compare-and-swap), `Staged diff empty`, `Staged diff has unrelated changes`, `Commit failed`, or on the post-update branch and HEAD check (8.6) |
| Item / URL | `Plan rejected` | The user rejected the plan (8.5) |
| Item / URL | `Working tree not clean` | Uncommitted changes at 8.4, or at a re-check in the 8.5 hand-off (before gathering evidence, right after gathering it, or right before the first edit) |
| URL | `PR head moved` | At 8.6 the PR head differs from the one Step 3 recorded and is not contained in HEAD (e.g. it advanced during plan approval) |
| URL | `Invalid URL` | Step 2 |
| URL | `Fetch failed: <reason>` | A Step 4 request failed, a comment Step 4 fetched is missing from Step 5's listing, or a comment is in no review thread / a pending comment has no `databaseId` (Step 4) |
| URL | `Not in this PR` | The fetched comment/review belongs to another PR (Step 4) |
| URL | `Already resolved` | The `#discussion_r…` comment's review thread is already resolved, so nothing is evaluated (Step 4) |
| URL | `No unresolved feedback` | A `#pullrequestreview-…` review whose line comments are all in resolved threads and whose body is empty (Step 4) |
| URL | `No unresolved review threads` | A plain PR URL with no unresolved review thread left to evaluate — all resolved, or answered by the user's own last comment; review summary bodies and PR conversation comments were not evaluated (Step 4) |
| URL | `No actionable feedback` | A `#pullrequestreview-…` review with no body and no line comments (Step 4) |
| URL | `No implementation plan needed` | No item needs a fix (8.3) |
| URL | `N committed, M failed` | Summary of a URL whose plan ran (8.6); a covered item counts by the outcome it takes (8.7) |
| URL | `Needs checkout alignment` | Step 3 or an 8.5 checkout-identity check found a mismatch the main conversation must decide on |
| Run | `Cancelled` | The user cancelled at Step 3 |

A covered item (Step 7) takes its covering item's outcome: the same `Committed <sha>` when that
item is committed, and that item's label otherwise.

**End this URL** (used throughout): print the reason, record the URL's outcome from the table,
and continue with the next URL at Step 2. After the last URL, print the cross-URL summary (see
the end of Step 8) if more than one URL was given.

## Steps

### Step 1 — Arguments

First, if Plan Mode is active, return one line saying this skill needs Plan Mode off, and stop.

With no URL, ask the user for one. With several, the fork runs each URL through Steps 2–8.5 as
its own independent pass, **one at a time, in the order given**. The main conversation then
executes each URL's hand-off in that same order, finishing one URL's implementation before the
next URL's plan approval; because a later plan is written before earlier fixes are committed, the
8.5 hand-off re-checks each later plan against the current tree.

If the first argument is `--continue-unaligned`, strip it and record it for Step 3. Do not pass
it to URL validation; the flag applies to every URL of this invocation, which is why Step 3.3's
hand-off re-runs only the approved URL(s) with it.

### Step 2 — Validate URL format

Any leading `--continue-unaligned` flag has already been stripped in Step 1. Parse the remaining
arguments as URLs. Each must match one of the following patterns:

1. **Review comment** (line-level):
   `https://github.com/<owner>/<repo>/pull/<number>#discussion_r<comment_id>`
2. **PR review** (overall summary):
   `https://github.com/<owner>/<repo>/pull/<number>#pullrequestreview-<review_id>`
3. **Whole PR** (every unresolved review thread):
   `https://github.com/<owner>/<repo>/pull/<number>`, with no fragment.

In every pattern, `/pull/<number>` may be followed by `/files` or `/changes` (the PR's files
view, old and new) and/or a query string (`?…`), so a link copied from the files view matches
too. Any other fragment (`#r<id>`, `#diff-…`, …) makes the URL invalid rather than being
ignored: ignoring it would silently turn a request for one comment into an evaluation of the
whole PR (`reply-review` can ignore one only because it always covers the whole PR).

- Extract `owner`, `repo`, and `pull_number`; for the first two patterns also extract the
  trailing numeric ID. Each must match its character set in full — `owner` `[A-Za-z0-9-]+`,
  `repo` `[A-Za-z0-9._-]+`, `pull_number` and the ID `[0-9]+` — or the URL does not match. Only
  these validated values and GitHub-generated IDs and SHAs from the API (digits / hex only,
  e.g. `{comment_id}`, `{commit_id}`) are written straight into commands: those character sets
  hold no shell syntax. Anything PR-controlled still goes through a variable (Steps 3 and 6).
  Shell variables do not survive from one Bash call to the next, so run the lines that bind such
  a variable (`pr_*`, `review_path`, `me`) in the same call as every command that uses it; a later
  call repeats the binding lines to re-bind it from the API, never retyping the value. The one
  exception is the PR head SHA 8.6 compares against, which is the value Step 3.1 printed (hex,
  so written in directly).
- Determine `comment_type`: `review_comment` for `#discussion_r`, `pr_review` for
  `#pullrequestreview`, and `pr` for the plain PR URL (pattern 3).
- If the URL matches none of the patterns, say so and end this URL (`Invalid URL`).

### Step 3 — Verify branch alignment (read-only in fork; decisions in main conversation)

The PR's head branch name is PR-controlled, like a review `path` (Step 6): bind it from the API
into a shell variable and only ever use the variable, never the retyped name.

1. Fetch the PR's head branch, repository and commit:

   ```bash
   pr_json="$(gh api repos/{owner}/{repo}/pulls/{pull_number})"
   pr_branch="$(jq -r '.head.ref' <<<"$pr_json")"
   pr_head_repo="$(jq -r '.head.repo.full_name' <<<"$pr_json")"
   pr_head_sha="$(jq -r '.head.sha' <<<"$pr_json")"
   pr_base_sha="$(jq -r '.base.sha' <<<"$pr_json")"
   printf 'PR head: %s\n' "$pr_head_sha"
   printf 'PR base: %s\n' "$pr_base_sha"
   ```

   The printed `PR head` SHA is the one 8.6 compares against, so it stays in the transcript; the
   printed `PR base` SHA, which Step 6's review-body listing diffs from, stays there likewise.

   If this fails (e.g. network error, bad credentials), output a warning and proceed to Step 4.
2. Get the current local branch with `git branch --show-current`, print it, and save it for the
   8.5 hand-off. Also print `git rev-parse HEAD` as the **evaluated HEAD**, saved for the same
   hand-off. If the directory is not a git repository, output a warning and proceed to Step 4.
3. If the `--continue-unaligned` flag was recorded in Step 1, report which checkout-alignment
   check is being skipped (branch mismatch, or PR head not an ancestor of HEAD), include the usual
   warning, and continue with the evaluation for this run only. The guard is unchanged for runs
   without the flag.

   If the flag is **not** set and the branches do not match, or if
   `git merge-base --is-ancestor "$pr_head_sha" HEAD` fails (HEAD is behind, diverged, or the
   commit is not available), the fork **does not continue**. Instead, report the observed state
   precisely (PR branch, current branch, HEAD/ancestor state) and append a **hand-off block**
   that tells the main conversation what decision is needed and how to proceed. The executable
   options are: realign the checkout (switch to the PR branch, or fast-forward to the PR head when
   possible; never on a fork PR) and re-run the skill; or cancel. If the main conversation decides
   to evaluate on the current checkout anyway, it re-runs the skill with `--continue-unaligned`
   **only for the URL(s) whose skipped check the user approved**; any other URL still to be
   (re-)evaluated runs in a separate invocation without the flag, so the override never reaches a
   URL nobody approved it for. End this URL with the outcome `Needs checkout alignment`.

### Step 4 — Fetch the comment, review, or unresolved threads

Any failed request below: output the error and end this URL (`Fetch failed: <reason>`).

**Line-comment fields** — kept for every line comment fetched here: `id`, `html_url`, `body`,
`path`, `line` / `original_line` (ending line), `start_line` / `original_start_line` (starting
line of a multi-line comment), `side` / `start_side` (`LEFT` or `RIGHT`), `diff_hunk`,
`original_commit_id`, `commit_id` and `in_reply_to_id` (absent on a thread's first comment). The reviewed revision is `original_commit_id` (the commit
the comment was left on), with `original_line` / `original_start_line` its position there — on
the `RIGHT` side only: a `LEFT` line is a deleted line, which exists only on the diff's base side;
GitHub moves `commit_id` and `line` / `start_line` along as the PR advances, so they give the
comment's current position, not what the reviewer saw.

**PR membership check** — right after fetching the comment or review, and before using it,
confirm its `pull_request_url` equals
`https://api.github.com/repos/{owner}/{repo}/pulls/{pull_number}`. If not, report both URLs and
end this URL (`Not in this PR`). For `pr`, the comments come from the PR's own listing, so
their membership is inherent.

**Review-thread resolution state** — GitHub exposes a review thread's resolved state only
through GraphQL (`reviewThreads { isResolved }`); a REST review or comment has none. This
fetch is defined here and run at most once per URL, where each branch below says: it fetches
every review thread of the PR, paginating and saving the output to a file in the session's
scratchpad:

```bash
set -o pipefail; gh api graphql --paginate -f owner={owner} -f repo={repo} -F number={pull_number} -f query='
  query($owner: String!, $repo: String!, $number: Int!, $endCursor: String) {
    repository(owner: $owner, name: $repo) {
      pullRequest(number: $number) {
        reviewThreads(first: 100, after: $endCursor) {
          pageInfo { hasNextPage endCursor }
          nodes {
            id isResolved
            comments(first: 100) {
              pageInfo { hasNextPage }
              nodes { databaseId author { login } }
            }
          }
        }
      }
    }
  }' | tee <file>
```

Keep `reviewThreads`' `pageInfo` ahead of its `nodes`, and give the nested comments' `pageInfo`
no `endCursor`: `gh api --paginate` takes its cursor from the first `pageInfo` holding both
`hasNextPage` and `endCursor`, which must stay the threads'. A failed request: output the error
and end this URL (`Fetch failed: <reason>`). A REST review comment's `id` is the same number as
this query's `databaseId`.

A thread's **root comment** is its first comment, `comments.nodes[0]` (GitHub returns a thread's
comments oldest first). A thread may hold more than 100 comments, so that nested list can be
truncated; the resolved state and the root still come from it. To locate a comment id the visible
nodes do not hold (an older comment in a long thread), or to read a thread's later comments
(`pr`), fetch the full comments of the threads whose `comments.pageInfo.hasNextPage` is true,
with the same query shape as `reply-review`'s Step 2.3 (one per thread, by the GraphQL-generated
`id`, written directly):

```bash
set -o pipefail; gh api graphql --paginate -f id=<thread id> -f query='
  query($id: ID!, $endCursor: String) {
    node(id: $id) {
      ... on PullRequestReviewThread {
        comments(first: 100, after: $endCursor) {
          pageInfo { hasNextPage endCursor }
          nodes { databaseId author { login } }
        }
      }
    }
  }' | tee <thread file>
```

A failed request: output the error and end this URL (`Fetch failed: <reason>`). A comment found
in no thread after that: end this URL
(`Fetch failed: comment <id> not found in any review thread`).

#### If `review_comment`

```bash
gh api repos/{owner}/{repo}/pulls/comments/{comment_id}
```

Run the PR membership check, then keep the line-comment fields. Now fetch the review-thread
resolution state above and locate `{comment_id}` in it: if its thread is resolved, say so and end this URL
(`Already resolved`) — nothing is evaluated for a resolved thread. Otherwise it is the single
line-comment item; an **outdated but unresolved** thread is still evaluated.

#### If `pr_review`

```bash
gh api repos/{owner}/{repo}/pulls/{pull_number}/reviews/{review_id}
```

1. Run the PR membership check, then keep `body`, `state`, `commit_id`, `user` and `submitted_at`.
2. List the review's line comments:

   ```bash
   gh api --paginate repos/{owner}/{repo}/pulls/{pull_number}/reviews/{review_id}/comments
   ```

   This endpoint omits `line` / `original_line`, `start_line` / `original_start_line` and
   `side` / `start_side`, so fetch each listed comment again by its `id` (digits, written
   directly) and keep the line-comment fields from that response as `associated_comments`:

   ```bash
   gh api repos/{owner}/{repo}/pulls/comments/{id}
   ```

3. Only when there is at least one associated comment, fetch the review-thread resolution state
   above now (a review with none skips the fetch), locate each comment in it, and drop from
   `associated_comments` every comment whose thread is resolved; keep the rest in API order.
   Outdated but unresolved threads are kept. A comment found in no thread ends this URL
   (`Fetch failed: comment <id> not found in any review thread`).
4. If `body` is empty and no associated comment remains — none to begin with, or all dropped as
   resolved — end this URL: `No actionable feedback` when the review had no line comments at
   all, otherwise `No unresolved feedback`. A non-empty body is still evaluated however many of
   its line comments were filtered out.

#### If `pr`

A plain PR URL evaluates each unresolved thread's **pending comments** — those after the
authenticated user's last comment in the thread, every comment if the user has none there — the
same comments `reply-review`'s Step 3 matches drafts against, so every reply drafted here can be
posted (8.8).

1. Fetch the review-thread resolution state above. Each of the two `jq` blocks below binds the
   authenticated user's login `me` itself, in its own Bash call, since shell variables do not
   survive between calls (Step 2); a failed lookup ends this URL with `Fetch failed: <reason>`.
   Keep the threads with `isResolved == false`; outdated but unresolved threads are included, and
   a thread with no comment is skipped. Sort them by their root comment's `databaseId` ascending,
   so item order — and the plan's — is deterministic, and print each one's pending comments'
   `databaseId`s, or `truncated` for a thread whose nested comment list is incomplete. The saved
   paginated output is a stream, so slurp it:

   ```bash
   me="$(gh api user --jq .login)" && [ -n "$me" ] || { echo 'login lookup failed' >&2; exit 1; }
   jq -sr --arg me "$me" '
     def pending: ([to_entries[] | select(.value.author.login == $me) | .key] | last) as $i
       | if $i == null then . else .[$i + 1:] end;
     [ .[].data.repository.pullRequest.reviewThreads.nodes[]
       | select(.isResolved == false and (.comments.nodes | length) > 0) ]
     | sort_by(.comments.nodes[0].databaseId) | .[]
     | if .comments.pageInfo.hasNextPage then "\(.id)\ttruncated"
       else "\(.id)\t\(.comments.nodes | pending | map(.databaseId) | @json)" end' <file>
   ```

   For a `truncated` thread, fetch its full comments with the per-thread query above and take
   its pending comments from that list instead, keeping the thread's place in the order:

   ```bash
   me="$(gh api user --jq .login)" && [ -n "$me" ] || { echo 'login lookup failed' >&2; exit 1; }
   jq -sr --arg me "$me" '
     def pending: ([to_entries[] | select(.value.author.login == $me) | .key] | last) as $i
       | if $i == null then . else .[$i + 1:] end;
     [.[].data.node.comments.nodes[]] | pending | map(.databaseId) | @json' <thread file>
   ```

2. Drop a thread whose pending list is empty: the user's comment is its last, so it has already
   been answered (as `reply-review`'s Step 2.4 drops it). If no thread remains, end this URL
   (`No unresolved review threads`). Review summary bodies are not evaluated for a plain PR URL
   (only an explicit `#pullrequestreview-…` URL evaluates one), and PR conversation comments are
   out of scope, so a PR whose only remaining feedback is of those kinds still ends here; the
   outcome must not read as "nothing left to do", so print this line with it:

   ```text
   Review summary bodies and PR conversation comments were not evaluated; pass a review's #pullrequestreview-… URL to evaluate its body.
   ```
3. A pending comment whose `databaseId` is null cannot be fetched: end this URL
   (`Fetch failed: thread <thread id> has a comment with no databaseId`) before any lookup.
4. Fetch all review comments on the PR once, saving the listing to a file in the session's
   scratchpad for step 5 and for reuse by Step 5 step 1:

   ```bash
   set -o pipefail; gh api --paginate repos/{owner}/{repo}/pulls/{pull_number}/comments | tee <comment file>
   ```

   A failed request: output the error and end this URL (`Fetch failed: <reason>`).
5. For each kept thread, in that order, and each of its pending comments, in thread order, select
   that entry from the listing, keeping the line-comment fields (`{comment_id}` is digits,
   written directly):

   ```bash
   jq -sj --argjson id {comment_id} 'add | map(select(.id == $id)) | if length == 1 then .[0] else error("absent") end' <comment file>
   ```

   A nonzero exit means the comment is missing from the listing: end this URL
   (`Fetch failed: comment <id> is missing from the PR's comment listing`). The listing is the
   PR's own comments, so each entry's membership in the PR is inherent. Each pending comment is
   one **line-comment item**; the thread's earlier comments are context (Step 5), not more items.

#### Normalize into items

Everything after this step works on a list of **items**, so a single comment, a review with many
line comments, and a whole PR run through the same flow — they differ only in how many items
there are, and a plain PR URL produces no review-body item.

- `review_comment` → one **line-comment item** (the fetched comment), when its thread is
  unresolved.
- `pr_review` → one **line-comment item** per entry in the filtered `associated_comments`, in
  API order, then one **review-body item** at the end if the review's `body` is not empty.
- `pr` → one **line-comment item** per pending comment of each unresolved thread, threads
  ordered by root `databaseId` ascending and comments in thread order; no review-body item.

Steps 5–7 branch on the item's kind (line comment / review body), never on `comment_type`.

### Step 5 — Gather thread context

A review comment or review is often part of a longer conversation. Reconstruct it so the
evaluation accounts for prior clarification or rebuttal — in particular whether earlier rounds
already accepted, rejected or refined the point, whether the item is a follow-up that narrows or
shifts the request, and any author push-back or reviewer concession.

Only unresolved threads become items (Step 4). The listing fetched here still holds every
comment, resolved threads included; that is fine as context. A `pr` item is one of its
thread's pending comments, and step 3 collects that whole thread, earlier rounds included.

#### Line-comment items

1. Fetch **all** review comments on the PR — once per URL, shared by every line-comment item —
   saving the listing to a file in the session's scratchpad for step 4 (for `pr`, reuse the
   listing Step 4 step 3 already fetched and saved):

   ```bash
   set -o pipefail; gh api --paginate repos/{owner}/{repo}/pulls/{pull_number}/comments | tee <file>
   ```

2. Build the reply graph from `in_reply_to_id` (absent on a thread's first comment).
3. For each item, follow the chain back to the thread's root, collect **all** comments in that
   thread (ancestors and descendants), and include them in chronological order in the item's
   analysis.
4. For each item, first replace its `body` with the `body` of the entry with the same `id` in the
   saved listing — the snapshot the digest below hashes — printed with `{comment_id}` the item's
   own `id` (digits, written directly):

   ```bash
   jq -sj --argjson id {comment_id} 'add | map(select(.id == $id)) | if length == 1 then .[0].body else error("absent") end' <file>
   ```

   Step 4's `body` is not used before this point, so the evaluation and the digest always
   describe the same body: the posting routes (8.8, `reply-review`) accept a draft only while the
   current digest matches the recorded one, so the digest must describe the body that was
   evaluated, not one edited between Step 4's fetch and this listing. A nonzero exit means the
   comment was deleted after Step 4: end this URL
   (`Fetch failed: comment <id> no longer exists`).

   Then compute the item's **thread digest** from the same saved listing — the thread's
   comments (the root `R`, and those with `in_reply_to_id == R`) sorted by id, each as id NUL
   body NUL, hashed — with `{root_id}` the root's `id` (digits, written directly):

   ```bash
   jq -sj --argjson r {root_id} 'add | map(select(.id == $r or .in_reply_to_id == $r)) | sort_by(.id) | .[] | "\(.id)\u0000\(.body)\u0000"' <file> | git hash-object --stdin
   ```

   The printed SHA is the thread as this pass evaluated it; Step 7's detail block records it, so
   8.8 and `reply-review` can tell whether the thread changed after the evaluation.

#### Review-body item

Review summaries have no `in_reply_to_id`, so build context from chronology instead:

1. Fetch **all** reviews on the PR:

   ```bash
   gh api --paginate repos/{owner}/{repo}/pulls/{pull_number}/reviews
   ```

2. Sort by `submitted_at` and include the chronologically adjacent reviews (from the same reviewer
   or any other) in the item's analysis.

### Step 6 — Gather code context

**Never write a review-provided path into a command** — not as a bare token, not inside quotes,
not in a jq filter. A path is PR-controlled and can contain `'`, `$(`, a backtick or `;`, which
would end a quoted string or the jq expression and run as shell syntax. Bind it from the API
response into the shell variable `review_path` and use only that variable afterwards. (Not
`path` — in zsh, `path` is tied to `$PATH`, so assigning it breaks every later command.)
Command substitution strips trailing newlines, which a git path may end in, so every binding
prints the path with nothing added (`jq -ej`, which also exits nonzero on a null or missing value
that `-r` would print as `null`), appends a sentinel `x` only when the whole pipeline succeeded,
and strips it again in the same call — a binding with no sentinel has failed: stop rather than
use it:

```bash
review_path="$(set -o pipefail; <command printing the path> && printf x)"
case $review_path in *x) review_path=${review_path%x} ;; *) echo 'review_path binding failed' >&2; exit 1 ;; esac
```

**Reading a file at a commit** — given `$review_path` and a `commit_id`:

```bash
if git cat-file -e "{commit_id}^{commit}" 2>/dev/null; then
  git show "{commit_id}:$review_path"
else
  enc="$(jq -rn --arg p "$review_path" '$p | split("/") | map(@uri) | join("/")')"
  gh api "repos/{owner}/{repo}/contents/$enc?ref={commit_id}" --jq '.content' | base64 --decode
fi
```

#### Line-comment items

For each item, using **that item's own** `original_commit_id`, path and `original_*` line range
(items on the same file but different commits are handled separately):

1. Bind its path — `{comment_id}` is the item's own `id`:

   ```bash
   review_path="$(set -o pipefail; gh api repos/{owner}/{repo}/pulls/comments/{comment_id} | jq -ej .path && printf x)"
   case $review_path in *x) review_path=${review_path%x} ;; *) echo 'review_path binding failed' >&2; exit 1 ;; esac
   ```

2. Read the file at the item's `original_commit_id` (block above, with it as `{commit_id}`). If
   `side` (or, for a multi-line comment, `start_side`) is `LEFT`, the commented lines are deleted
   ones that this file no longer contains: do not look them up by number here — find them in
   `diff_hunk`, and use this file only for the surrounding code.
3. Fetch that commit's diff for the file (the item's `diff_hunk` already gives the immediate
   context; an empty result means that commit did not touch the file, so rely on `diff_hunk`):

   ```bash
   gh api repos/{owner}/{repo}/commits/{original_commit_id} | jq --arg path "$review_path" '.files[] | select(.filename == $path) | .patch'
   ```

#### Review-body item

There is no single path or line, so gather broader context. The review body is judged on the
net diff of the PR as of the evaluated HEAD — what GitHub's PR diff would show if the evaluated
HEAD were the PR head — listed from pinned revisions, never from the live PR (whose head may have
moved, or been force-pushed, since Step 3.1).

1. List the files of the net diff from the PR base to the evaluated HEAD, numbered from 0, with
   `{pr_base_sha}` the `PR base` Step 3.1 printed and `{evaluated_head}` the evaluated HEAD Step
   3.2 printed (both hex, written directly). The three dots diff from their merge base, as
   GitHub's PR diff does, so a local commit that undoes a PR change drops that file, and the
   listing holds under `--continue-unaligned` too:

   ```bash
   (set -o pipefail; git diff -z --no-renames --ignore-submodules=none --name-only {pr_base_sha}...{evaluated_head} | jq -Rs 'split("\u0000")[:-1] | to_entries[] | {index: .key, filename: .value}')
   ```

   A file's patch, with `review_path` bound as in step 2:
   `git --literal-pathspecs diff --ignore-submodules=none {pr_base_sha}...{evaluated_head} -- "$review_path"`.
   `--literal-pathspecs` keeps a path holding `*`, `?` or `[` from also matching other files.
   Porcelain `git diff` honors `diff.ignoreSubmodules` and a committed `.gitmodules` `ignore`
   setting, which would hide a changed submodule, so every `git diff` in this step passes
   `--ignore-submodules=none`.

   Every listing in this step runs in a `set -o pipefail` subshell, as the bindings do: without
   it, a failing `git diff` or `gh api` still leaves `jq` exiting 0 on an empty or partial input,
   which would read as a successful listing of no files. A nonzero exit means the listing failed:
   a failed net-diff listing → use the fallback below; a failed fallback listing (compare,
   local-commits or live PR-files) → the Reasoning says which files could not be listed and the
   Confidence is Medium at most — the review body is never silently judged on a partial list.

   When the PR base is not available locally (`git cat-file -e {pr_base_sha}^{commit}` fails),
   fetch that one commit from the base repository first, then run the net-diff listing as usual
   (`{owner}` / `{repo}` validated in Step 2, `{pr_base_sha}` hex — all written directly):

   ```bash
   GIT_TERMINAL_PROMPT=0 git fetch --no-tags --no-write-fetch-head https://github.com/{owner}/{repo}.git {pr_base_sha}
   ```

   It creates no ref, writes no `FETCH_HEAD` and leaves the working tree alone — it only adds
   objects to `.git` — so it is the fork's one write and keeps the tree read-only.
   `GIT_TERMINAL_PROMPT=0` makes a credential prompt fail rather than block the non-interactive
   fork. A failed or denied fetch is not an error: it leads to the fallback.

   **Fallback** when that fetch failed, or the net-diff listing failed: list the
   remote part with the compare API on the pinned revisions, numbered from 0 (`{pr_head_sha}` the
   `PR head` Step 3.1 printed):

   ```bash
   (set -o pipefail; gh api repos/{owner}/{repo}/compare/{pr_base_sha}...{pr_head_sha} | jq '.files | to_entries[] | {index: .key, filename: .value.filename, status: .value.status, patch: .value.patch}')
   ```

   and, only when the evaluated HEAD differs from the PR head, the files the local commits on top
   of it change, numbered from 0 on their own:

   ```bash
   (set -o pipefail; git diff -z --no-renames --ignore-submodules=none --name-only {pr_head_sha}...{evaluated_head} | jq -Rs 'split("\u0000")[:-1] | to_entries[] | {index: .key, filename: .value}')
   ```

   The union of the two approximates the net diff and is not it. It is a superset of the net diff
   only when `merge-base({pr_base_sha}, {evaluated_head})` equals the merge base of the base and
   the PR head, which — without the base commit locally — holds when all three of these do:
   - (a) the evaluated HEAD descends from the PR head
     (`git merge-base --is-ancestor {pr_head_sha} {evaluated_head}` succeeds);
   - (b) the local commits include no merge: `git rev-list --merges {pr_head_sha}..{evaluated_head}`
     exits 0 and prints nothing (a base commit can only enter the local history through a merge);
     any output, or a nonzero exit, means (b) does not hold;
   - (c) the PR head is not already contained in the base: the `.status` the call below prints is
     `ahead` or `diverged` (`behind` or `identical` means a local commit may be in the base too).

   The compare listing above prints only `.files`, so `.status` (and `.merge_base_commit.sha`,
   which the per-file check below uses) comes from one more call on the same pinned revisions:

   ```bash
   gh api repos/{owner}/{repo}/compare/{pr_base_sha}...{pr_head_sha} --jq '.status, .merge_base_commit.sha'
   ```

   A check that fails to run counts as its condition not holding. Even when all three hold, the
   superset may also hold a file a local commit undid, which is in both listings but not in the net diff.
   Either way, the Reasoning says the scope is this approximate listing, and does not call a
   listed file part of the net diff on the listing alone.

   For each union file the verdict rests on (named by the body or cited by the Reasoning),
   membership is settled by comparing the file at the evaluated HEAD with it at
   `merge-base({pr_base_sha}, {evaluated_head})` — the net diff's own merge base, not necessarily
   the one the compare response reports for the PR head. Establish it first:
   - When the PR base commit is available locally (`git cat-file -e {pr_base_sha}^{commit}`
     succeeds), compute it with `git merge-base --all {pr_base_sha} {evaluated_head}`; a nonzero
     exit, or more than one line of output, leaves membership unknown.
   - Otherwise, use the `.merge_base_commit.sha` the extra compare call above printed only when
     conditions (a), (b) and (c) all hold, since the two merge bases are then the same commit.
   - Otherwise membership is unknown: the Reasoning says so and the Confidence is Medium at most.

   Write the merge base established (hex) directly as `{merge_base_sha}`, with `review_path` bound
   as in step 2 and in the same Bash call. When that merge base is available locally
   (`git cat-file -e {merge_base_sha}^{commit}` succeeds), settle membership with git, which
   compares contents and file mode, and covers an addition or a deletion, in one check:

   ```bash
   git --literal-pathspecs diff --quiet --no-renames --ignore-submodules=none {merge_base_sha} {evaluated_head} -- "$review_path"; echo "exit=$?"
   git rev-parse "{evaluated_head}:$review_path"   # nonzero = absent at the evaluated HEAD
   ```

   `--literal-pathspecs` keeps a path holding `*`, `?` or `[` from being read as a glob. Exit 0 →
   not in the net diff; exit 1 → in it (absent at the evaluated HEAD → deleted in it); any other
   exit leaves the file's membership unknown.

   Otherwise, compare blob SHAs through the contents API:

   ```bash
   enc="$(jq -rn --arg p "$review_path" '$p | split("/") | map(@uri) | join("/")')"
   gh api "repos/{owner}/{repo}/contents/$enc?ref={merge_base_sha}" --jq '.sha'   # 404 = absent at the merge base
   git rev-parse "{evaluated_head}:$review_path"                                 # nonzero = absent at the evaluated HEAD
   ```

   Absent at both → not in the net diff; different blob SHAs, or absent at exactly one side → in
   it (absent only at the evaluated HEAD → deleted in it). The same blob SHA at both leaves
   membership unknown: the contents API does not report the file's mode at the merge base, so a
   mode-only change (which the net diff lists) cannot be told apart. Any unknown membership, and any
   other failure of these checks, is said in the Reasoning, and the Confidence is Medium at most.

   Four cases leave that union possibly partial, and each is treated like a failed fallback
   listing — the Reasoning says which files may be missing and the Confidence is Medium at most:
   - The compare API returns at most 300 changed files for the whole comparison (GitHub REST
     docs, "Compare two commits", "Working with large comparisons"), so when the compare listing
     holds 300 or more entries the remote part may be truncated.
   - If the PR head commit is not available locally either
     (`git cat-file -e {pr_head_sha}^{commit}` fails), skip the local listing: the verdict rests
     on the remote listing only, and the local commits' changes are unlisted (the evaluated HEAD,
     being local, then necessarily differs from the PR head).
   - When the evaluated HEAD does not descend from the PR head (`--continue-unaligned`), the
     union can also hold PR changes the evaluated HEAD lacks and miss net-diff files — a change
     made before `merge-base({pr_head_sha}, {evaluated_head})` and undone later on the PR side is
     in neither listing.
   - When the evaluated HEAD descends from the PR head but (b) or (c) above does not hold — the
     local commits include a merge, or the compare reports the PR head already contained in the
     base — the union can miss net-diff files: a base change that a local merge resolved to the PR
     side is in neither listing (the compare stops at the PR head, and the file is unchanged
     between the PR head and the evaluated HEAD), yet it differs between the evaluated HEAD and
     their actual merge base.

   With the failed-listing rule above and the live PR-files listing below, every listing that may
   be partial caps the Confidence at Medium, which sends the item through Step 7's "Confirming
   Medium / Low confidence" (and to "Awaiting evidence" if it stays there).

   If Step 3.1 printed no PR base (its request failed) or Step 3.2 no evaluated HEAD, the scope
   cannot be pinned: list the live PR files instead (`--paginate --jq` would filter each page on
   its own, so the pages are joined with `jq -s add` first), say so in the Reasoning, and record
   the Confidence as Medium at most:

   ```bash
   (set -o pipefail; gh api --paginate repos/{owner}/{repo}/pulls/{pull_number}/files | jq -s 'add | to_entries[] | {index: .key, filename: .value.filename, status: .value.status, patch: .value.patch}')
   ```

2. If the body names specific files or functions, read each of those files at the review's
   `commit_id` (block above), and at the evaluated HEAD per "Every item" below. A named file that
   step 1 listed (in the net-diff listing, absent at the evaluated HEAD = deleted in the net diff;
   under the fallback, step 1's per-file check decides) is bound by its step 1
   `index` (digits, so written directly as `{index}`) in the same Bash call — from the same
   listing command step 1 showed it in, never retyping the filename from the review body or from
   step 1's output. For the net-diff listing:

   ```bash
   review_path="$(set -o pipefail; git diff -z --no-renames --ignore-submodules=none --name-only {pr_base_sha}...{evaluated_head} | jq -Rejs --argjson i {index} 'split("\u0000")[:-1][$i]' && printf x)"
   case $review_path in *x) review_path=${review_path%x} ;; *) echo 'review_path binding failed' >&2; exit 1 ;; esac
   printf 'review_path: %q\n' "$review_path"
   ```

   For a fallback listing, the first line's command is instead:
   - the compare listing —
     `gh api repos/{owner}/{repo}/compare/{pr_base_sha}...{pr_head_sha} | jq -ej --argjson i {index} '.files[$i].filename'`;
   - the local-commits listing —
     `git diff -z --no-renames --ignore-submodules=none --name-only {pr_head_sha}...{evaluated_head} | jq -Rejs --argjson i {index} 'split("\u0000")[:-1][$i]'`;
   - the live PR-files listing —
     `gh api --paginate repos/{owner}/{repo}/pulls/{pull_number}/files | jq -ejs --argjson i {index} 'add | .[$i].filename'`.

   Confirm the printed `review_path` is the `filename` step 1 showed for that index in that
   listing; if not (only the live PR-files listing can change in between), start this item's
   step 1 again.

   A named file absent from every step 1 listing — one the net diff does not touch, so it has no
   index — is bound the way "Every item" binds a cited file with no API source: write its path to
   a file in the session's scratchpad with the Write tool, then
   `review_path="$(cat <file> && printf x)"` followed by the sentinel check and
   `printf 'review_path: %q\n' "$review_path"` above, and confirm the printed path is the one
   intended — never write the path into a command. Then read it at the review's `commit_id`
   ("Reading a file at a commit") and at the evaluated HEAD as for a listed file. "Untouched by
   the net diff" holds for the net-diff listing, and under the fallback only in the superset case
   (step 1's conditions (a), (b) and (c) all hold and no listing is possibly partial). Where step 1
   leaves the union possibly partial — a compare listing that may be truncated, an evaluated HEAD
   that does not descend from the PR head, local commits that include a merge, or a PR head the
   compare reports already contained in the base — a named file absent from every listing may still
   be in the net diff: it is bound the same way, and the Reasoning does not call it untouched by
   the PR. An
   unlisted named file absent at both revisions is one the body names that does not exist — note
   it in the Reasoning.

#### Every item

The verdict is judged on the code at the **evaluated HEAD** Step 3.2 printed, not at the revision
the item was raised on: 8.8's recheck and `reply-review`'s no-action recheck take the evaluated
HEAD as the code the verdict rests on. When the evaluated HEAD differs from that revision — a
line comment's `original_commit_id`, a review body's `commit_id` (a review's own `commit_id`
stays at the reviewed commit) — also read each file the item points at, and every file its
Reasoning will cite, at the evaluated HEAD:

```bash
git show "{evaluated_head}:$review_path"
```

The evaluated HEAD is always a local commit, so there is no contents-API fallback; a nonzero exit
for a missing path means the file is absent there — note it as such. Bind `review_path` in the
same Bash call: a file the item points at the same way its line-comment or review-body step bound
it (by comment id; by its index in the net-diff or fallback listing; or, for a named file absent
from every listing, through the scratchpad as below); any other cited file, which has no API
source, by writing its path to a file in the session's scratchpad with the Write tool, then
`review_path="$(cat <file> && printf x)"` followed by the sentinel check above.

The reviewed revision shows what the reviewer saw; the verdict is judged on the evaluated HEAD's
code, and the Reasoning notes where it differs (fixed since, or changed in a way that matters to
the item). If Step 3.2 printed no evaluated HEAD (not a git repository), judge at the reviewed
revision and say so in the Reasoning; `reply-review`'s no-action recheck then does not pass, as
it requires that SHA.

### Step 7 — Evaluate validity

Evaluate **every item independently** — is its claim true of the code it points at (a line
comment: its lines; a review body: the net diff from the PR base to the evaluated HEAD (Step 6; under its
fallback, the approximation it describes) or the files it
names) as that code stands at the
evaluated HEAD (Step 6, "Every item" — 8.8's recheck and `reply-review`'s no-action recheck take
the evaluated HEAD as the code the verdict rests on), and is the change it asks for worth making?
A vague review body that only asks questions may need no code change. Beyond that, hold each item
to:

1. **Project conventions** — Does it align with the project's documented rules (check `.claude/CLAUDE.md` and `docs/*.md`)?
2. **Language / library / framework / external-service correctness** — When the item concerns usage
   of a language runtime, library, framework, or external service (e.g., REST API, cloud SDK),
   verify the claim against the **official documentation of the exact version the project uses**.
   Prefer official docs (API reference, language spec, release notes, vendor API docs) over blog
   posts or Stack Overflow. If the docs do not cover the point, inspect the source code or make a
   controlled test request directly. Do not rely on memory or general assumptions.
3. **Regression / security / data-integrity risk** — If the item proposes or implies a code change, consider whether adopting it could break existing behavior (regression), weaken security boundaries, or corrupt data. Focus especially on:
   - **Security**: authorization checks, input validation, secrets handling, injection vectors, and race conditions (e.g., TOCTOU).
   - **Data integrity**: transaction boundaries, unique / foreign-key constraints, merge semantics (`DatabaseMerger`, `MergeSql`, `SyncRepository`), FTS index consistency (`articles_fts` lifetime rules), and logical-deletion timestamps.
   - Verify the proposal does not violate documented critical constraints (e.g., `.claude/CLAUDE.md` "Critical constraints", `docs/sync-architecture.md`).
4. **Likelihood is not a verdict** — An item reporting a reachable failure path or race is not Invalid, or only Partially Valid, because its window is narrow or it "practically never happens" (`.claude/CLAUDE.md` "Error handling and race conditions"). Judge whether the interleaving or failure is reachable, not how often.

A review-body item is evaluated only for what it raises **beyond** the review's line-comment
items — for a `#pullrequestreview-…` URL, the associated comments left after resolved threads
were dropped (Step 4). If everything it says is already covered by them, its verdict is **No
action needed — covered by the line comments**, and it gets no reviewer-facing reply of its own
(Step 8). A body restating a point whose line comment was dropped as resolved is therefore
evaluated on its own; the code at the evaluated HEAD normally settles it.

Once every item is evaluated, compare the items needing a code change (8.1's Fix & commit) with
each other — two comments of one thread or one review often ask for the same change. An item whose
required change is identical to another's is **covered by** that item (the earlier in item order
covers the later), and its Reasoning records `Covered by <covering item's Comment URL>`, naming an
item that is not itself covered. Planned apart, the later of the two would find nothing left to
change, and `.claude/etc/per-item-commit.md` §4 step 5's empty staged diff would stop the whole
run. Items whose changes overlap without being identical — one wholly containing the other, or
each only partly overlapping — stay separate: the shared part is planned under the earlier one,
and the later is limited to its own remainder (empty when its change is wholly contained in the
earlier's) and records the shared part under **Relies on** (8.5).

For every item, record its **Validity** (Valid / Invalid / Partially Valid), **Confidence**
(High / Medium / Low, as defined in `.claude/etc/review/common.md` §6), and **Reasoning**. Do not
print this immediately: Step 8 surfaces it, first as a row in the summary table, then as this
per-item detail block:

```markdown
## Evaluation

**URL**: <the item's Comment URL — see 8.1>
**Finding summary**: <one-line paraphrase of the item's point, not a verbatim quote>
**Validity**: [Valid / Invalid / Partially Valid]
**Confidence**: [High / Medium / Low]
**Thread digest**: <sha — line-comment items only: Step 5 step 4's printed SHA>

### Reasoning
[Your analysis. Cite specific lines or docs where applicable.]
```

#### Confirming Medium / Low confidence

Any item whose Confidence is **Medium** or **Low** — whatever its Validity, so an Invalid
verdict is not dismissed on a guess either — must be backed by evidence that directly
observes the claim before its verdict is final. The fork phase is read-only: it inserts no
temporary code and creates no test files, so start with code-trace confirmation. An item still
at Medium or Low after that is marked **Awaiting evidence**: its Reasoning records the evidence
that would settle it — what to observe, and where. The 8.5 hand-off has the `implementer` agent
gather and judge it per `.claude/etc/temporary-instrumentation.md` before plan approval, so
evidence that refutes the item keeps it out of the plan.

- **Where the outcome goes**: the `implementer` agent the 8.5 hand-off dispatches gathers and
  judges the evidence; the main conversation records its reported evidence (what was inserted,
  what was observed, any mock and why it does not affect the conclusion — or why the comment
  cannot be observed at runtime) and verdict in the item's Reasoning, and updates Validity /
  Confidence from it. The main conversation never judges the evidence itself, since this skill
  does not pin its model.
- **A reproducing test** written while gathering evidence is temporary and is removed with the
  other probes; if it would serve as the fix's test, the item's plan section says so.
- **Outcomes** — the evidence **confirms** the item → Fix & commit, except an item recorded
  Invalid above: the evidence shows its claim holds, not that the change is worth making, so the
  8.5 hand-off asks the user with `AskUserQuestion` — giving its Invalid grounds (from its
  Reasoning), the evidence and a recommendation — whether to adopt it; adopted → Fix & commit,
  declined → **No action needed**, its reviewer reply (8.2) saying why no change is being made;
  **refutes** it → **No action needed**; **neither confirms nor refutes** it
  (`.claude/etc/temporary-instrumentation.md` §2) → **No action needed** (unconfirmed), its
  Reasoning recording what was tried, and its reviewer reply (8.2) saying the point could not be
  confirmed and what evidence would settle it.

### Step 8 — Take action (fork prepares the report and plan; main conversation approves and implements)

Every URL goes through the same steps below, whether it has one item or many.

#### 8.1 — Summary table

Before printing any item's detail block or taking any action, print one Markdown table with a
row per item, in item order:

| Comment URL | Finding summary | Validity | Confidence | Next action |
| --- | --- | --- | --- | --- |

- **Comment URL** — for a line-comment item, its `html_url` (fall back to `path`:`line` /
  `original_line` if missing); for a review-body item, the `pullrequestreview-...` URL.
- **Finding summary** — a concise one-line paraphrase (not a verbatim quote) of the item's point.
- **Validity** / **Confidence** — that item's Step 7 Validity / Confidence (provisional for an
  item awaiting evidence).
- **Next action** — **Fix & commit** (Valid/Partially Valid + code change needed),
  **Covered by `<Comment URL>`** (a change another item makes, Step 7), **Awaiting evidence**
  (Step 7) or **No action needed**.

This table is a preview; 8.7 reports what actually happened to each item.

#### 8.2 — Detail blocks and reviewer replies

Right after the table, print every item's Step 7 detail block in item order, so the reasoning
is visible before the plan is approved; they are not printed again during execution.

Directly after the detail block, output a suggested reply for the reviewer as a fenced
```markdown``` code block the user can copy into GitHub — this skill never posts it — for every
**No action needed** item, except a review body covered by the line comments: why no change is
being made.

A **Fix & commit** item — Partially Valid included — gets no reply here: until its plan is
approved and its fix verified and committed, a reply promising the change could turn out false.
An item **Awaiting evidence** gets none either: its verdict is not final. Each such item's reply
is drafted in this form **exactly once**, when its outcome is known (the 8.5 hand-off says where):

- refuted or unconfirmed by the evidence (`No action needed`) — when the evidence settles it: why
  no change is being made, or that the point could not be confirmed and what would settle it
  (Step 7); confirmed, the item becomes Fix & commit and follows the points below — an item Step 7
  recorded Invalid only once the user adopts it, and declined (`No action needed`) it gets its
  reply, why no change is being made, at that decision;
- `Committed <sha>` — at the end of the URL's run, after its last Fix & commit item, when a
  branch or HEAD mismatch stops the run, or when the post-update branch and HEAD check stops it
  and its commit is still contained in the confirmed branch (§4 step 5's containment check):
  what was changed;
- `Commit not on branch <sha>` — when the run stops: the commit was created but the confirmed
  branch no longer contains it (another process reset or deleted the branch after `update-ref`
  succeeded) — write the commit's SHA and the branch's state as two separate facts, and do not
  say the change is included;
- `Verification failed: <reason>` — at the failure: the change was attempted but is not included
  yet and remains under consideration;
- `Branch mismatch` — when the run stops: the same as for `Verification failed`;
- `Not processed: run stopped` — when the run stops: no change was attempted for it and it
  remains planned;
- `Staged diff empty` / `Staged diff has unrelated changes` / `Commit failed` — when the run
  stops: the same as for `Verification failed`, stating the actual stop reason — for `Staged
  diff empty` that nothing of the item's changes was staged, for `Staged diff has unrelated
  changes` that edits beyond the item got into the staged tree, for `Commit failed` that the
  commit could not be created;
- `Plan rejected` — at the rejection: it is not being addressed this time;
- `Working tree not clean` at the check right before the first edit — at that stop: it is not
  being addressed this time and is not included yet.

A covered item (Step 7) is treated as a Fix & commit item here: its reply is drafted when its
covering item's is, mirroring that item's outcome — for `Committed <sha>`, that the change was
made in that commit together with the covering item's fix.

No reply is drafted for a Fix & commit or Awaiting evidence item when the URL ends before any
item is applied — `Working tree not clean` at 8.4 or at the checks before or right after
gathering evidence, `Needs checkout alignment` at the 8.5 hand-off's checkout-identity checks
before or right after gathering evidence, `Needs checkout alignment` or `PR head moved` at its
pre-implementation checks, or a stale plan sent back for a re-run: a re-run evaluates those items
again and drafts their replies then. The stop says so, and so does the closing summary (8.7).
A URL that ends before Step 7 has no evaluated item, so it drafts no reply at all.

A Partially Valid item's reply also says which part was left alone and why.

Compose it from the Step 7 Reasoning (and the item's outcome, once known) as plain, polite
prose for a public PR reply (no internal labels like "Confidence: Low"), opening with a brief nod
to what the item pointed out. Write it in the language of the reviewer's own `body`; if that
cannot be confidently identified, use English.

**Every suggested reply is paired with the URL it answers** — never output a reply block on its
own. Put a `**Reply to**: <url>` line directly above the code block, where `<url>` is the item's
Comment URL from 8.1 (if that fell back to `path`:`line`, show that instead; the pairing still
holds):

- **Thread-capable target** (`#discussion_r…`, a line-comment item) — the reply is posted in that
  thread. If the item is the thread's first comment (no `in_reply_to_id`), the thread already
  identifies what it answers, so the reply body does not repeat the URL. If the item is itself a
  reply in the thread (`in_reply_to_id` set), GitHub threads are flat and cannot show which reply
  it answers, so open the reply body with the target URL, using the same lead-in as below.
- **Any other target** (`#pullrequestreview-…` for a review-body item, `#issuecomment-…`, and
  anything else that is not `#discussion_r…`) — GitHub has no thread reply for it, so the reply
  lands in the PR's conversation. Also open the reply body itself with the target URL, phrased in
  the reply's language: `In reply to <url>:` in English, `<url> への返信です：` in Japanese, and an
  equally natural lead-in for any other language.

For example, for a review-body item:

````markdown
**Reply to**: https://github.com/<owner>/<repo>/pull/<number>#pullrequestreview-<id>

```markdown
In reply to https://github.com/<owner>/<repo>/pull/<number>#pullrequestreview-<id>:

Thanks for the review. 〈Why no change is being made.〉
```
````

#### 8.3 — Nothing to fix

If no item is **Fix & commit** or **Awaiting evidence**, say so and end this URL
(`No implementation plan needed`).

#### 8.4 — Guards

Before planning anything:

1. Check `git status --porcelain`. If it prints anything, warn, draft no reply (8.2), and end
   this URL (`Working tree not clean`) — a failed-verification revert (8.6)
   must never be able to destroy pre-existing uncommitted work in the same file. A clean result
   here is the baseline for 8.6's re-check.

#### 8.5 — Plan and hand-off (fork writes the file; main conversation approves and implements)

The fork phase performs only the planning write; approval and execution are left to the main
conversation.

1. Write the plan to `~/.claude/plans/evaluate-review-{id}-{run_id}.md` (`{id}` = the URL's
   trailing numeric ID, the comment or review id, or `pr<number>` for a plain PR URL, which has
   none; `{run_id}` is a random token the fork generates when it writes the file;
   if the path already exists, it regenerates the token rather than overwriting — a bare
   timestamp would not close the collision, since two runs can write within the same
   millisecond), so two sessions evaluating the same review comment or PR never share a file. The fork
   passes the resulting full path through the hand-off block below, so the main conversation and
   the hand-off's `refine-plan` step use that passed path instead of re-deriving the name from
   the ID. The plan holds:
   - **Context** — what the review pointed out and why it matters.
   - **One section per Fix & commit item**, in item order — a covered item (Step 7) gets none —
     each with:
     - **Also answers** — only when the item covers others: their Comment URLs
     - **Relies on** — only for a later item whose change overlaps an earlier item's without
       being identical (Step 7): one entry per earlier item it overlaps, giving that item's
       Comment URL and the exact shared Changes, which this item makes itself only if they are
       not already committed in this run. Its **Files to modify** include the shared part's
       files, its **Changes** hold only its remainder ("none" when its change is wholly
       contained), and its **Verification** confirms its whole point, shared part included
     - **Files to modify** — exact file paths (a review-body item may span several files)
     - **Premise files** — the files to modify plus every file the item's Reasoning, and each
       covered item's, cites, as exact repo-relative paths; the hand-off's staleness test
       (step 2) checks this list. When
       the item's Reasoning rests on something not existing ("no doc covers X", "no test for
       Y"), it also lists every directory searched, repo-relative with a trailing `/` (`./` for
       a repo-wide search) — a file added later cannot be listed by its own path
     - **Changes** — concrete, line-level actions
     - **Verification** — the tests, build targets and manual checks that confirm this item,
       and each covered item's point. For an item whose evidence will come from temporary
       instrumentation and whose effect is measurable, add "re-measure per 8.6".
   - **One section per Awaiting evidence item** too, in item order with the others, marked
     pending that evidence: confirmed, it proceeds like a Fix & commit item — an item Step 7
     recorded Invalid only once the user adopts it, its section dropped if declined
     (`No action needed`); refuted (`No action needed`) or unconfirmed (`No action needed`,
     unconfirmed), its section is dropped. Its **Premise files** line, defined as above, also
     lists every file its evidence would observe.
   - **Commit Strategy** — one commit per item, in item order, per
     `.claude/etc/per-item-commit.md` §4, made after that item's verification passes.
2. Append a **hand-off block** that tells the main conversation exactly what to do. It runs
   the **checkout-identity check** at three points — before gathering evidence, right after
   gathering it, and before the first edit — with or without `--continue-unaligned`. The check
   passes only when all of these hold:
   - the current branch is the branch Step 3.2 printed or — only when that branch is a version
     branch (`v*`) — the feature branch an earlier URL of this run created with `/feature-branch`
     before its first commit (`.claude/etc/per-item-commit.md` §4); the main conversation records
     that branch's name when it creates it;
   - HEAD is the evaluated HEAD Step 3.2 printed, or descends from it
     (`git merge-base --is-ancestor <evaluated HEAD> HEAD`) and every commit in
     `git rev-list <evaluated HEAD>..HEAD` is one this run committed (its `Committed <sha>`
     outcomes, an earlier URL's included);
   - unless Step 3.3 skipped the ancestry check under `--continue-unaligned`,
     `git merge-base --is-ancestor <PR head> HEAD` succeeds, with the `PR head` SHA Step 3.1
     printed.

   Commits this run made pass it; a commit by another process or the user, a reset that discarded
   the evaluated commit, or a branch switch fails it — the verdicts then rest on a tree that is
   gone. On failure, commit nothing, draft no reply (8.2), and end this URL
   (`Needs checkout alignment`).

   The hand-off block's steps:
   - If an earlier URL of this run has already committed fixes, run
     `git diff --name-only --no-renames --ignore-submodules=none <evaluated HEAD> HEAD`, with the
     evaluated HEAD Step 3.2 printed (`--no-renames` so a renamed file lists its old path too, and
     `--ignore-submodules=none` so a changed submodule is listed whatever `diff.ignoreSubmodules` /
     `.gitmodules` say). A listed path matches a
     **Premise files** entry ending in `/` when it lies under that directory (`./` matches every
     path), and any other entry only when equal. If any listed path matches an entry in any
     section's **Premise files**, the plan is stale: do not approve it; re-run
     `/evaluate-review` for this URL alone instead, drafting no reply for this pass's items (8.2).
     No overlap → continue. The test needs no judgment, so it may run in the main conversation,
     whose model this skill does not pin (`audit-claude-config`'s "Pin coverage after a
     hand-off"); an overlap that turns out harmless — a broad directory entry included — costs
     only a re-evaluation by the pinned fork.
   - If any item is **Awaiting evidence**: confirm `git status --porcelain` still matches 8.4's
     clean baseline (if not, commit nothing, draft no reply (8.2), and end this URL —
     `Working tree not clean`), and run the checkout-identity check, so evidence is never
     gathered on another tree. If it passes, check that the HEAD reflog has entries: when
     `git reflog show HEAD | wc -l` prints 0 (the reflog is disabled or missing), the run cannot
     prove that no branch round trip happens while gathering, so treat it as a failure of that
     check — say why, commit nothing, draft no reply (8.2), and end this URL
     (`Needs checkout alignment`) before gathering. Otherwise record the HEAD reflog digest and
     print it, so it stays in the transcript:
     `git reflog show HEAD --date=raw --format='%H %gd %gs' | git hash-object --stdin`. Also
     create a marker file at a fresh path in the session scratchpad (`touch "$marker"`) and print
     its path; the third check below compares modification times against it. Then delegate
     gathering and judging each such item's evidence to the `implementer` agent,
     passing the item's claim, its Reasoning, the evidence Step 7 recorded to observe,
     `.claude/etc/temporary-instrumentation.md`, and this instruction: remove every probe, then
     return what was inserted and what was observed (any mock, what it replaced, and why it does
     not affect the conclusion), every path it created, edited or deleted (probes, reproducing
     tests), repo-relative, and a verdict — confirms, refutes or neither. When a manual run
     is needed (that file's §1), the agent returns the steps; ask the user for the result with
     `AskUserQuestion` and pass it back to the same agent with `SendMessage` for the verdict.
     Then, before applying any verdict, check the tree three times:
     - Confirm `git status --porcelain` is back to the baseline. If not, commit nothing, draft no
       reply (8.2), and leave the changes as they are — never revert them: they may be the user's
       edits or a probe the agent left behind, which the user should inspect. End this URL
       (`Working tree not clean`) and re-run once the tree is clean.
     - Run the checkout-identity check again, and confirm the HEAD reflog digest, recomputed
       with the same command, equals the one recorded before gathering — a manual run leaves time
       for a reset or a switch to another clean branch, which the status check alone does not
       catch, and a round trip (switch away, run there, switch back) leaves the branch, HEAD and
       the PR-head ancestry unchanged but still appends HEAD reflog entries. (A digest, not an
       entry count: reflog expiry during gathering could remove as many entries as a round trip
       adds; with the digest, expiry only causes a safe stop.) The digest sees only this checkout:
       a run the user makes in another checkout is outside what this skill can observe. Nor can
       the marker check below tell an edit to a file the `implementer` itself probed from its own,
       and a manual run's result is the user's own report (edits the user makes during it are
       theirs). Likewise it cannot see a transient file another process creates and deletes in a
       directory holding a path the `implementer` reported: that directory is excluded, and the
       exclusion cannot be narrowed, since the agent's own Edit/Write replaces a file atomically
       and bumps its directory's mtime even for an in-place probe edit. A real fix would need
       filesystem event monitoring (no portable tool installed by default) or an isolated
       checkout (not adopted, see the marker check below). If the identity check or the digest
       comparison fails, commit nothing, draft no reply (8.2), and end this URL
       (`Needs checkout alignment`).
     - List the tracked files, and the directories holding tracked files, modified after the
       marker — another process or session in this checkout can edit a tracked file, run
       something and restore it, leaving the status, HEAD and the digest unchanged, and a
       directory's mtime also catches a transient file created and deleted in it:

       ```bash
       git ls-files -z | MARKER="$marker" xargs -0 sh -c 'for f; do find "./$f" -prune -newer "$MARKER"; done' _
       git ls-files -z | xargs -0 sh -c 'for f; do case "$f" in */*) d=${f%/*};; *) d=.;; esac; printf "%s\0" "./$d"; done' _ | sort -zu | MARKER="$marker" xargs -0 sh -c 'for d; do find "$d" -prune -newer "$MARKER"; done' _
       ```

       The marker reaches `sh -c` through `MARKER`, never as a positional parameter: skill
       loading replaces positional parameters in this text with the skill's arguments. They print
       `./`-prefixed paths (the repository root as `./.`). Remove from the output the
       paths the `implementer` reported and their parent directories (the root for a top-level
       file). If anything is left, commit nothing, draft no reply (8.2), and end this URL
       (`Working tree not clean`) naming those paths, leaving the tree as it is, as for the
       status check. (Gathering in an isolated checkout instead was not adopted: a fresh worktree
       lacks the gitignored `local.properties` — cloud API keys, see `docs/build.md` — and
       `appleApp/Local.xcconfig`, so the evidence would describe a different build.)

     Only then apply the verdict (Step 7's outcomes). Drop the plan section of a refuted or
     unconfirmed item and draft its reviewer reply in 8.2's form. For each Invalid item the
     evidence confirmed, ask the user now whether to adopt it, per Step 7's outcomes; drop a
     declined item's plan section and draft its reviewer reply in 8.2's form. If no section
     remains, end this URL (`No implementation plan needed`).
   - First, outside plan mode, refine the plan through the Agent tool with `model: "opus"` and
     `effort: "medium"`: a general-purpose agent told to invoke the `refine-plan` skill with the
     hand-off-carried plan file path as its argument. Refining is judgment-bearing, so the pin
     must cover it, and
     a skill's own `model:` does not apply when Claude invokes it. When the agent returns a
     blocking question, ask the user with `AskUserQuestion` and pass the answer back to the same
     agent with `SendMessage`; repeat until it reports convergence. Then call `EnterPlanMode` and
     `ExitPlanMode` to submit the refined plan for user approval. This approval is the whole
     URL's one-time run confirmation (`.claude/etc/per-item-commit.md` §1). If the user rejects it, implement
     nothing, commit nothing, draft each Fix & commit item's reply (8.2), and end this URL
     (`Plan rejected`).
   - Right before the first edit, re-run `git status --porcelain` and confirm it still matches
     8.4's clean baseline. If it no longer does, commit nothing, draft each Fix & commit item's
     reply (8.2), and end this URL (`Working tree not clean`).
   - Re-fetch the PR head with
     `gh api repos/{owner}/{repo}/pulls/{pull_number} --jq '.head.sha'` and compare it with the
     `PR head` SHA Step 3.1 printed. Never re-bind it from the API here: that returns the new
     head, and the comparison would always pass.
     - **Same SHA** → run the checkout-identity check (above). Plan approval leaves time for a
       commit, a reset or a branch switch, and a switch can leave the PR head an ancestor of HEAD
       while the current branch is wrong, so the status check alone is not enough.
     - **Different SHA, but the fetched SHA is already in HEAD** (`git merge-base --is-ancestor <sha> HEAD`)
       → run the checkout-identity check (above); if it passes, continue.
     - **Otherwise** → commit nothing and end this URL (`PR head moved`).

     Whichever of these checks ends this URL, draft no reply (8.2).
   - For each **Fix & commit** item, in item order (one item's failure never stops the rest,
     except a run-ending stop of `.claude/etc/per-item-commit.md` §4 ("Run-ending stops"),
     which ends the run: `Branch mismatch` for the item whose changes the stop left uncommitted (a step 2 mismatch, or step 5's failed
     compare-and-swap), `Commit failed: <reason>` for step 5's failed
     `git commit-tree`, `Staged diff empty` for step 5's empty staged diff, `Staged diff has
     unrelated changes` for a staged diff holding unrelated changes, `Committed <sha>` for the
     item the post-update branch and HEAD check stopped the run on when its commit is still
     contained in the confirmed branch (§4 step 5's containment check), `Commit not on branch
     <sha>` when that check found the confirmed branch no longer contains it — another process
     reset or deleted the branch after `update-ref` succeeded —, `Not processed: run stopped`
     for the ones after the stop;
     when the run stops, draft each of those items' reply (8.2)):
     implement that item's section of the approved plan, verify per
     `.claude/etc/per-item-commit.md` §2 (re-measuring first when the plan says so, which the
     `implementer` agent does: it measures, judges whether the improvement is real, removes the
     measurement code and reports the figures and its verdict, which the main conversation acts
     on), and commit
     per `.claude/etc/per-item-commit.md` §4. On failure, revert per
     `.claude/etc/per-item-commit.md` §3, record `Verification failed: <reason>`, and draft the
     item's reply (8.2). A covered item (Step 7) has no section and is skipped here; it takes its
     covering item's outcome (Outcomes).

     If the `implementer` reports that the item's planned change is already present at HEAD and
     names the commit of this run that made it (one of this run's `Committed <sha>`) — an overlap
     Step 7 could not see, such as with an item whose evidence was confirmed only here — stage
     nothing: run the item's verification on HEAD as it is, and record the item as covered by that
     commit (`Committed <that sha>`) if it passes, or `Verification failed: <reason>` (nothing to
     revert) if not, drafting its reply (8.2). Any other empty staged diff still ends the run per
     `.claude/etc/per-item-commit.md` §4 (`Staged diff empty`).

     For an item with **Relies on**, take each entry in turn: if its shared part is already
     committed in this run — the relied-on item ended `Committed <sha>`, or an earlier item
     relying on the same entry made it in its place — do not make it again; otherwise implement
     it together with the item's remainder, so an earlier item that failed and was reverted
     (`.claude/etc/per-item-commit.md` §3) does not take the shared part out of this one. With
     nothing left to implement (an empty remainder whose shared parts are all committed), stage
     nothing and commit nothing: run the item's verification on HEAD as it is and record
     `Committed <the earliest sha holding a shared part>` — with ` (relies on <the others>)`
     (Outcomes) when the shared parts are held by more than one commit — if it passes, or
     `Verification failed: <reason>` (nothing to revert) if not, drafting its reply (8.2) as the
     already-present path above does — so §4 step 5's empty staged diff is never reached.
     Otherwise verify and commit per `.claude/etc/per-item-commit.md` §2 and §4 as for any item,
     recording ` (relies on <sha>[, <sha>…])` (Outcomes) after its own SHA for each shared part it
     did not make itself.
   - When the run ends — after the last Fix & commit item, or when a branch or HEAD mismatch stops
     it — draft the reply (8.2) for each item committed in this run.
   - Delegate implementation to the `implementer` agent and test writing to the `test-writer`
     agent; both have their own frontmatter pinning `model: opus`, so precision is preserved even
     though the main conversation's model is not pinned by this skill.
   - Once every URL of the invocation is finished, run 8.8.

#### 8.6 — Fix, verify, commit each item

**Executed in the main conversation** per the hand-off block from 8.5.

#### 8.7 — Closing summary

**Executed in the main conversation** after 8.6. Output a short summary listing, for each item
(its Comment URL), its verdict and its item outcome from the Outcomes table. Every reply has
already been drafted at the point 8.2 assigns it; the summary drafts none of its own. A covered
item (Step 7, or one 8.5 found already committed) is listed, and counted in the URL's
`N committed, M failed`, by the outcome it took.

A URL that ends at one of 8.2's stops before any item is applied gets this summary where it
ends — in the fork at 8.4 — listing each item's verdict and, for its Fix & commit and Awaiting
evidence items, the URL's outcome and that they got no reply because a re-run evaluates them
again.

#### Multiple top-level URLs

If more than one URL was given, after the last one finishes, output one final cross-URL summary
— in the order the URLs were given — listing each URL and its URL outcome from the Outcomes
table. This is in addition to each URL's own Step 8 output.

#### 8.8 — Offer to post replies

**Executed in the main conversation**, once per invocation, after every URL has finished (after
the cross-URL summary, when there is one) — not while a URL is still pending, such as one waiting
on Step 3's checkout-alignment decision. It runs however each URL ended, including the ends with
no 8.5 hand-off block (8.3, 8.4, a Step 2 or Step 4 URL outcome): the fork's report therefore
always ends with one line telling the main conversation to run 8.8 once every URL is finished.

1. If no reply drafted in this invocation answers a review thread (a `#discussion_r…` URL), do
   nothing.
2. Otherwise ask with `AskUserQuestion` which of these to do:
   - **Wait for the push, then post these replies** (step 4) — offered, first, only when this
     invocation has at least one `Committed <sha>` item. The user may name when to start checking or
     a different limit through "Other" (e.g. "check from 11:35").
   - **Run `/reply-review` now** (step 3).
   - **Don't post**.

   The question states that:
   - `reply-review` replies only to unresolved threads that are No action needed or whose commit
     is already pushed to the PR. This skill never pushes, so a `Committed <sha>` item is left out
     unless its commit has already been pushed to the PR by the time `reply-review` runs; one
     pushed later can be replied to by running `/reply-review <pr-url>` again — provided the
     thread still passes its checks then (the fix is still intact at the PR head, and no newer
     comment in the thread is left unevaluated).
   - `reply-review` covers every unresolved review thread of the PR, not only the ones this
     invocation drafted replies for: it judges the others from the code and may draft replies for
     them too. Every reply it would post, whichever its source, is listed for approval — with the
     option to leave some out — before anything is posted.
   - A reply to a review summary (`#pullrequestreview-…`) is not posted by `reply-review`; it is
     posted by hand.
3. If the user chooses `/reply-review`, invoke the `reply-review` skill once per PR involved, with that
   PR's URL. It picks up the replies drafted here, and its own Step 5 has the user approve the
   exact replies before anything is posted.
4. If the user chooses to wait, do the following once per PR involved. Choosing it approves the
   replies exactly as drafted at 8.2; this step posts nothing else.
   1. **Record the baseline** (before waiting). The replies to post are this invocation's drafted
      replies to `#discussion_r…` comments — `Committed` and `No action needed` alike; a reply to a
      review summary is left to be posted by hand. When the same comment was evaluated more than
      once in this invocation (once by its own URL, once through its review's URL, or once
      through a plain PR URL), only the most recent pass's outcome and drafted reply count, as in
      `reply-review`'s Step 3; an earlier pass's are superseded whatever they were, so a comment
      whose latest outcome is neither
      `Committed` nor `No action needed` gets no reply here. Find each one's thread with `reply-review`'s
      Step 2 thread query (the thread holding the reply's target comment `databaseId`), noting its
      node `id` and its first comment's `databaseId`, then fetch it as `reply-review`'s Step 6.1
      re-fetch does and record its comment list (`databaseId` and `body`, in order) as the
      baseline. Save that re-fetch's output to a file in the session's scratchpad (append
      `| tee <file>` to its command) and compute the baseline's thread digest from it, as Step 5
      step 4 does:

      ```bash
      jq -j '.comments | sort_by(.databaseId) | .[] | "\(.databaseId)\u0000\(.body)\u0000"' <file> | git hash-object --stdin
      ```

      From that list, determine each thread's **pending comments** — those after the
      authenticated user's last comment in it (`gh api user --jq .login`, as in `reply-review`'s
      Step 2.4), every comment if the user has none there. Only a draft answering a pending
      comment is used: a draft for a comment at or before the user's last comment has already been
      answered and is dropped, as `reply-review`'s Step 3 ignores an outcome recorded for an
      earlier comment, so no comment is answered twice. Leave out, with the reason, a
      thread that is already resolved; one with no pending comments (the user's comment is its
      last) as already answered, as `reply-review`'s Step 2.4 drops it; and one whose pending
      comments are not all covered by a reply here — one has none because this invocation did
      not evaluate it (a follow-up) or its latest outcome gets no reply (above). This mirrors
      `reply-review`'s Step 3 classification, so a follow-up between two drafted comments is not
      silently skipped over. Then leave out, with the reason "thread changed since evaluation — run
      `/evaluate-review` on it again", a thread for which the thread digest recorded (Step 7's
      detail block) by the latest pass of **any** item still kept for it differs from the
      baseline's, or that pass recorded none: an edit, deletion or follow-up made between the
      evaluation and the baseline would otherwise go unnoticed, since step 3 compares only against
      the baseline. This errs on the side of not posting — a bot editing its own comment
      (CodeRabbit's "Addressed in commits" note, say) also leaves the thread out. Group the
      remaining replies by thread: a thread with several gets one reply combining
      them in comment order, each part keeping its own `In reply to <url>:` lead-in when it
      answers a comment other than the thread's first, as `reply-review`'s Step 4 does — no draft
      for a pending comment is dropped.
   2. **Wait for the push** with `Bash` `run_in_background` (never a foreground sleep): an until
      loop that, every 30 seconds, re-reads the PR head and ends once
      `gh api repos/<owner>/<repo>/compare/<sha>...<PR head> --jq .status` is `identical` or
      `ahead` for every `Committed <sha>` among this PR's replies that step 1 kept, and every SHA
      its ` (relies on …)` suffix (Outcomes) names — a commit whose reply step 1 left out, or
      whose reply answers a review summary, does not hold up the others. If step 1 kept no reply
      for this PR, post nothing for it and skip the wait; a PR
      whose kept replies hold no such SHA does not wait and goes straight to step 3. By default
      it checks every 30 seconds for at most 60 minutes; a start time the user named means
      checking starts then and runs for at most 60 minutes from it, and a limit the user named
      replaces the 60 minutes. If the limit is reached, post nothing, and say the replies can
      still be posted later with
      `/reply-review <pr-url>`.
   3. **Recheck each reply just before posting it.** Re-fetch its thread as `reply-review`'s
      Step 6.1 does, and skip it (`Skipped: thread changed since approval`) if the thread is now
      resolved or its comment list differs from the baseline. For a `Committed` reply, also run
      `reply-review`'s Step 3 pushed-and-intact check against the current PR head — for its SHA
      and for every SHA its ` (relies on …)` suffix (Outcomes) names — and skip it if any check
      fails. For a `No action needed` reply (other than one the user declined at 8.5),
      run `reply-review`'s Step 3 no-action recheck from the evaluated HEAD that Step 3.2 printed
      for the URL whose pass produced the reply (the latest pass, per step 1; each URL of an
      invocation has its own) to the current PR head, and skip it
      (`Skipped: code changed since the reply was judged`) if it does not pass. For a combined
      reply (step 1), every part is checked this way and any failing part skips the whole reply.
      Follow those steps as `reply-review` defines them rather than restating
      them here. A failed request also skips the reply, so a failure never leads to a post.

      The mechanical parts of those checks — the compare status, the blob comparisons, whether the
      evaluated HEAD equals the PR head — stay in the main conversation. Their two judgment
      branches are judgment-bearing, so they are delegated through the Agent tool with
      `model: "opus"` and `effort: "medium"` (as 8.5 does for `refine-plan`), to a general-purpose
      agent, one call per branch reached:
      - a `Committed` reply whose pushed-and-intact check is `ahead` with a file differing from the
        commit's blob: "is the fix still clearly there at the PR head?", given the commit SHA, the
        item's section of the approved plan (for a covered item, the section of the item whose
        commit holds its change; for a relies-on SHA, the item's **Relies on** entry, the shared
        Changes, that the SHA holds), the PR head and the differing files' indexes in the
        `commits/<sha>` listing — a renamed entry's old path restored at the PR head included,
        given by that entry's index and marked as its `previous_filename` — the agent binds each
        path by its index per `reply-review`'s PR-controlled-path rule (Step 3; the old path
        through its `previous_filename` binding), never retyping it;
      - a `No action needed` reply whose cited files are unchanged but whose evaluated HEAD differs
        from the PR head: "does the recorded reason rest on something not existing (no caller, no
        test, no doc covering it)?", given the reason.

      The agent's verdict decides. Fix not clearly intact, a reason resting on something not
      existing, an uncertain answer, or a failed request skips the reply as the failed check
      above does — a failed pushed-and-intact check for the first branch,
      `Skipped: code changed since the reply was judged` for the second.
   4. **Post** the drafted text (combined as in step 1, otherwise unchanged): write it to a file
      in the session's scratchpad, then
      `gh api -X POST repos/<owner>/<repo>/pulls/<number>/comments/<first-comment-databaseId>/replies -F body=@<file> --jq .html_url`.
      Record a failure and go on with the next reply. Never resolve a thread.
   5. **Report** one table, one row per thread: # / target comment URL (for a combined reply, the
      thread's newest target) / `Posted <reply-url>`, `Skipped: <reason>` or
      `Failed: <error summary>`.
