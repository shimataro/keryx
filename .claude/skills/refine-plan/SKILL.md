---
name: refine-plan
description: Iteratively review and refine a drafted plan (implementation plan, design doc, or the active Claude Code Plan Mode plan) against a fixed checklist — open questions, data integrity, UI/UX friction, redundant/inefficient steps, drift from the current codebase, scope creep, risk/reversibility, verification coverage, step sequencing, consistency between changes, and regressions in existing behavior. Auto-fixes each issue found and restarts the checklist from the top until a full pass is clean or a genuine user decision is needed, then trims the plan down to only the finally-agreed content. Invoke explicitly with /refine-plan — e.g. right before ExitPlanMode — or when asked to "review/refine/refactor this plan" or "check the plan for issues".
model: opus
effort: medium
---

# Refine Plan

Review a plan document against the checklist below, fix what you can fix
yourself, and converge on a clean, final plan. This skill edits the **plan**,
never the code the plan describes.

## Target

Resolve which document to work on, in this order:

1. `$ARGUMENTS`, if given (a file path, or plan text pasted directly).
2. The active Claude Code Plan Mode plan file, if currently in Plan Mode
   (its path is named in the plan-mode system reminder).
3. Otherwise, ask the user which plan/design document to check.

## Checklist (run every item, every pass)

1. **Open questions & concerns** — list anything ambiguous, underspecified,
   or that the plan currently glosses over.
2. **Data integrity** — schema/state changes, concurrent access, merge/
   conflict handling, invariants that must hold before and after. Every
   reachable interleaving and failure path counts, however narrow its
   window (`.claude/CLAUDE.md` "Error handling and race conditions").
3. **UI/UX** — clarity of the resulting flow, reduced user effort, and
   consistent terminology; no regressions to existing patterns.
4. **Simplicity & efficiency** — drop redundant steps; flag anything doing
   more work than necessary; prefer the simpler approach when two achieve
   the same result.
5. **Match with the actual codebase** — cross-check every claim ("X doesn't
   exist yet", "Y already handles this") against the real source via
   Grep/Read, not memory or assumption. Flag anything the plan proposes
   that's already implemented, or that assumes an API/file that doesn't
   exist.
6. **Scope** — no unrequested extras (YAGNI), and nothing essential silently
   dropped.
7. **Risk & reversibility** — destructive, hard-to-reverse, or
   shared-system-affecting steps are called out explicitly and flagged for
   user confirmation at execution time, rather than silently planned.
8. **Verification** — the plan states how each change will be confirmed
   working (tests, manual steps, build/run) rather than ending at "make the
   change."
9. **Sequencing** — steps are ordered so prerequisites precede dependents
   (e.g. schema changes before code that reads the new schema).
10. **Consistency between changes** — when the plan makes more than one
    change, check them against each other, not only one by one:
    - **Contradictions** — no two changes demand incompatible things
      (e.g. one removes what another extends, or two specify different
      behavior, values, or names for the same thing).
    - **Side effects** — no change affects another in a way the plan does
      not account for: overlapping edits to the same code, state, schema, or
      setting; one breaking an assumption another relies on; or changes each
      correct alone but wrong together.

    Revise the plan to remove what you find; where one change
    intentionally builds on or affects another, say so in the plan.
11. **No regressions** — nothing that works today breaks, except behavior
    the plan intentionally changes, which it states explicitly:
    - **Dependents** — find what uses the code, schema, settings, or
      resources the plan changes or removes (on every platform and UI that
      shares them), and check that what it relies on still holds.
    - **Past fixes** — before removing or rewriting a guard, special case,
      or workaround, find out why it is there (comments, tests, git
      history, `docs/known-issues.md`) and keep what it protects.
    - **Tests** — behavior at risk is covered by an existing test, or the
      plan adds a test or manual check. What an existing test asserts is
      changed, weakened, or removed only when that behavior changes
      intentionally, never just to make the test pass. Adapting a test to
      a changed API, or strengthening it, is fine as long as it still
      checks the same behavior.

    Revise the plan to remove any regression you find.
12. **Commit strategy** — every plan includes a Commit Strategy section:
    - For multi-phase plans, the default is to create commits automatically
      in revertible units (one per phase or logical step) so each can be
      reverted independently without breaking the build or leaving the
      codebase inconsistent.
    - If the user explicitly requests no commits, record that preference
      instead.
    - Generate each commit message from its staged diff with the
      `commit-message` skill, following the Conventional Commits style.
    - Changes are never pushed; all work stays local.

## Iteration loop

Repeat until convergence:

1. Run the full checklist above against the current plan content.
2. Fix anything you can resolve yourself by editing the plan document, then
   **restart from checklist item 1** — a fix can invalidate an earlier
   "clean" verdict elsewhere (e.g. simplifying a step changes its
   data-integrity story).
3. If an issue needs the user's judgment (a genuine product/design decision,
   information only they have, a tradeoff with no clearly correct answer),
   stop and ask — batch multiple such questions together with
   `AskUserQuestion` rather than trickling them one at a time. When running as a
   subagent without `AskUserQuestion`, return the batched questions and stop
   instead of asking; the caller relays the answers.
4. Stop when one full pass finds zero fixable issues and zero open
   questions, or when you're blocked on the user.

On plans that take several passes, track per-pass checklist status (e.g. via
`TodoWrite`) so progress is visible.

## Finalize

Once the loop converges, rewrite the plan to contain **only the
finally-agreed content**: strip scratch notes, rejected alternatives,
resolved open questions, and commentary about the review itself. The result
should read as a clean, executable plan — not a changelog of the review.

## How to report

- Per iteration: what was found and what was fixed, one line each.
- End state: either "clean after N passes" or the specific question(s)
  still blocking convergence.
- Confirm the plan was trimmed to final content only.
