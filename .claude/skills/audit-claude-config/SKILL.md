---
name: audit-claude-config
description: Audit configuration under `.claude/`. Inspect CLAUDE.md, rules, skills (SKILL.md), subagents (agents/*.md), etc/ shared fragments, and settings(.local).json for outdated / incorrect / ambiguous / redundant / missing descriptions, files to add or remove, content that should be split from CLAUDE.md into rules/, role changes (rules↔skills↔agents), and model and effort assignments, then output recommended fixes with rationale. Invoke explicitly with /audit-claude-config [<restrictions>] — e.g. files or directories to leave unread. Also triggered by phrases like "review .claude", "audit settings/rules/skills/subagents".
model: opus
effort: medium
context: fork
---

# .claude Configuration Audit

Inspect everything under `.claude/` (`CLAUDE.md`, `rules/`, `skills/*/SKILL.md`, `agents/*.md`,
`etc/**` shared fragments, `settings.json`, `settings.local.json`) **following Claude Code official
best practices and
cross-checking against the current source code**, then output recommended fixes with rationale.

> This skill involves **high-accuracy judgments**. It runs in a forked subagent context, whose
> frontmatter pins `model: opus` at `effort: medium` for the audit run — the report, and any
> fixes applied during it. Anything done with the report afterwards runs in the user's own
> session.

> **Restrictions travel as arguments.** The fork does not receive the conversation, so an exclusion
> or limit agreed there (e.g. "don't read `settings.local.json`", "only `skills/`") reaches it only
> as the skill's arguments. When Claude invokes this skill, it must put every agreed
> restriction in the arguments. When the user types `/audit-claude-config` directly, the fork has
> no way to learn of a restriction from the conversation — include it in the arguments then too.
> An exclusion limits what the skill reads; it cannot unload the memory files the fork starts with
> (step 0).

## Restrictions

Arguments: $ARGUMENTS

Empty means no restriction. Otherwise it names what to leave unread, or the only things to read.

## Process

0. **Apply restrictions before reading anything.** If "Restrictions" above names any, drop the
   excluded files from the `find .claude -type f` listing and **never read an excluded file** —
   no `Read`, and no `grep` or `cat` over it — not even to check one point. Name each exclusion
   in the report, and report every check that depends on an excluded file — such as the
   `settings.json` / `settings.local.json` split below — as "not verified (excluded by the user)".
   The rule covers the reads this skill makes, and nothing earlier: the fork starts with the
   project's memory files already in its context — `.claude/CLAUDE.md`, `CLAUDE.local.md`, the
   docs `.claude/CLAUDE.md` `@`-imports, and the user's auto-memory — before step 0 runs. Excluding
   one of them keeps the skill from reading it again but cannot keep it out of the fork's context,
   so when a restriction excludes one of them — by naming it, or through a directory or allowlist
   restriction that leaves it out (e.g. "only `skills/`" excludes `.claude/CLAUDE.md`) — the report
   says so: "excluded from the skill's own reads; already present in the fork's startup context".
1. List and read every file under `.claude/` (`find .claude -type f`), except those step 0
   excluded. Also check whether `CLAUDE.md` exists separately at the repository root.
2. **Back up every claim against the current source** (see Verification points below). Do not guess
   "correct / outdated".
3. Summarize findings per category below and write **recommended fixes with rationale**. Write "none" when there is nothing to report.
4. If applying changes, confirm at the end with `git status` that only `.claude/` is affected.

## Investigation categories (output all six in this order)

1. **Outdated / incorrect / ambiguous / redundant / missing** — descriptions inconsistent with source,
   statements open to multiple interpretations, excessive duplication with other files, or missing items that should be documented.
2. **Files to add** — skills / agents / commands that are missing but should exist.
3. **Files to remove** — files that no longer serve a purpose or are duplicated.
4. **Should `CLAUDE.md` be split into `rules/`?** — If bloated (the official target is under 200
   lines), move what matters only for some files or tasks into a path-scoped rule (`paths:`), a skill,
   or a read-on-demand file. `@` imports do not help: imported files load at session start too.
5. **Files that should change roles** — e.g. ever-loaded doc → on-demand skill, rule → agent, etc.
6. **Model and effort assignments** — whether subagent/skill models and effort levels match their roles (see the model and effort policies below).

## Verification points (concrete back-up methods)

- **`@` imports resolve relative to the file.** From `.claude/CLAUDE.md`, `@../docs/foo.md` points to
  `docs/foo.md` at the repo root (`@.claude/foo.md` would wrongly point to `.claude/.claude/foo.md`).
  You can verify whether it actually reaches by checking if the file body is injected into the session
  context at the top of the conversation (this skill has previously detected a broken import because
  `ui-guidelines.md` was missing even though `docs/*.md` were expanded).
  Because this skill runs in a forked subagent context, this check observes the **fork's own fresh
  session context** against the current files. That is still valid evidence for the current config — a
  broken import is missing in the fork's context too — but it does not observe the user's live parent
  session. Report any finding that depends on the live parent session's state with that limitation
  noted.
- **`@` imports do not work in `agents/*.md`.** They are expanded in `CLAUDE.md`, but an agent
  definition's own `@path` is not — an agent that needs a document must be told to `Read` it by path.
  Flag any `@` import found in `.claude/agents/`: it is silently doing nothing. (Found once in
  `reviewer.md`, whose `@`-imported design doc turned out never to reach the agent; it has since
  been removed, so there is currently no `@` import under `.claude/agents/` to compare against.)
- **Shared fragments under `.claude/etc/`** are not auto-loaded and are not `@`-imported either;
  they reach an agent only because the agent is instructed to read them. Check that every file in
  `.claude/etc/` still has at least one reader, and that each reader names the correct path.
- **Verify existence of described symbols**: gradle task names, class names, file paths, constants, etc.
  should be checked with `grep`/`find` against the current source (e.g. `generateCommonMainKeryxDatabaseInterface`,
  `LICENSES_URL`, count of `.sq`/`.sqm` files).
- **Alignment with official best practices**:
  - Keep `CLAUDE.md` concise. Consider **converting large domain-specific guides (hundreds of lines) into on-demand skills** rather than importing them constantly (saves context when only loaded for related work).
  - Check whether the split between `settings.json` (shared, committed) and `settings.local.json` (personal, gitignored) is appropriate (safe shared permissions in the former, machine-specific / personal permissions in the latter).
    If step 0 excluded either file, do not read it for this check; report the check as not verified.
  - Skill `SKILL.md` frontmatter should have a `name` and a sufficiently specific `description` for launch detection.
  - Subagent frontmatter should have `name`/`description`/plus `tools`/`model`/`effort` when needed.
- **Model policy**: Both subagents (`agents/*.md`) and skills (`SKILL.md`) set `model:` and `effort:`
  in frontmatter; a skill that omits them inherits the caller session's. Work requiring high accuracy
  (detecting design violations, checking long documents against code, implementing or testing under
  many constraints, audits involving difficult judgment) should use `model: opus`. Well-scoped work
  centered on following existing patterns can use `sonnet`. Lightweight or reference-only skills may
  leave both unset.
- **Effort policy**: `effort: medium` is the baseline. Raise one to `high` only after a concrete miss
  at medium has been observed, and record why next to the setting. If a `sonnet` agent falls short,
  switch it to `opus` rather than raising its effort. Flag any `high`/`xhigh`/`max` without a stated
  reason, and any body text that asks the user to switch models instead of pinning one.
- **Pin coverage after a hand-off**: a `context: fork` skill's `model:` / `effort:` pins cover
  only the forked run; when it returns, the main conversation continues on the session's
  model. For every forked skill, check each step its hand-off leaves to the main conversation:
  judgment-bearing work (evaluating a claim, gathering or judging evidence, interpreting a
  measurement, deciding whether a finding holds) must be delegated to an agent whose
  *effective* model is `opus` and whose effective effort is at least the Effort policy's
  `medium` baseline — while interactive and mechanical steps (asking the user, plan approval,
  `git status` checks, applying a verdict an agent returned) may stay unpinned. Judge the
  effective values per call: an Agent call's `model` / `effort` parameter, when passed, takes
  precedence over the agent definition's `model:` / `effort:` frontmatter for that call;
  otherwise the frontmatter value applies. Settings can replace or cap those effective values:
  `CLAUDE_CODE_EFFORT_LEVEL` replaces the call's `effort` and the frontmatter's `effort:` (with
  `auto` / `unset`, no effort is sent at all and the API default applies);
  `CLAUDE_CODE_SUBAGENT_MODEL_FORCE=1` ignores the call's `model` and the frontmatter's `model:`
  and runs `CLAUDE_CODE_SUBAGENT_MODEL` (the main conversation's model when that is unset);
  `maxEffortLevel`, globally or per model as `modelSettings.<model>.maxEffortLevel`, caps effort
  only — a higher effort runs at the cap; the `fallbackModel` failover chain (Claude Code
  v2.1.247 and later) applies to pinned subagents and forked skills too: when a request fails
  over, the work continues on the first chain entry that accepts it, so a non-Opus entry runs the
  judgment work on that model — entries `availableModels` does not permit are dropped,
  `"default"` expands to the default model, and only the first three distinct models count;
  `ANTHROPIC_DEFAULT_OPUS_MODEL` in the `env` block sets the model the `opus` alias resolves to,
  for every `opus` alias the audit counts as Opus (a subagent's or forked skill's `model: opus`,
  an Agent call's `model: "opus"`, a forced `CLAUDE_CODE_SUBAGENT_MODEL=opus`, an `opus`
  failover entry) but not for a pin by full model ID, except that with `availableModels` set it
  cannot point an allowed alias at a model outside the list; `modelOverrides` replaces an
  Anthropic model ID with the string sent to the provider, for every ID an Opus pin resolves to
  (the ID behind the `opus` alias, which is `ANTHROPIC_DEFAULT_OPUS_MODEL`'s value when the
  redirect takes effect — the verdict's `availableModels` permits that value or there is no
  allowlist — and otherwise the built-in Opus ID, or the substitute described below when the
  allowlist blocks that; a full-ID Opus pin; a forced `CLAUDE_CODE_SUBAGENT_MODEL`; an Opus
  failover entry), and nothing checks that the mapped value belongs to the key's family; and an
  `availableModels` allowlist blocks any Opus pin whose value it does not permit (not only a
  list that permits no Opus model): an opus-pinned subagent (frontmatter or call parameter
  alike) runs on `CLAUDE_CODE_SUBAGENT_MODEL` if that is allowed, else on the main conversation's
  model (the calling subagent's, when nested), and a forked skill's `model: opus`, which runs in
  a subagent, falls back the same way.
  On the Anthropic API and Claude Platform on AWS only, a blocked `opus`
  alias is replaced by the latest Opus version the allowlist permits, so coverage
  holds there; on Amazon Bedrock, Google Cloud's Agent Platform, Microsoft Foundry
  and other providers a blocked alias falls back like any other blocked value.
  The provider is chosen outside `.claude/` (environment or user settings), so the report states
  this assumption: when the allowlist does not permit the `opus` alias itself but only specific
  Opus versions (a version prefix or a full model ID — which also disables the `opus` family
  wildcard), report an `opus` pin as covered only on the Anthropic API and Claude Platform on AWS,
  and not covered on other providers. Separately, on any provider other than the Anthropic API,
  when Claude Code cannot tell the parent conversation's model family (an Amazon Bedrock ARN it
  cannot look up, say), an `opus` alias pin runs on the parent conversation's model, so it is
  Opus only when the parent is; the parent model and the provider are chosen outside `.claude/`.
  Report an `opus` alias pin as covered on such providers only when the audited `env`'s
  `ANTHROPIC_DEFAULT_OPUS_MODEL` is identifiable as Opus and the verdict's `availableModels`
  permits it (or there is no allowlist), identified and split into the two verdicts as described
  below; otherwise state the assumption — covered on the Anthropic API, not verified on other
  providers, where it depends on whether the parent's family can be told — and never take an
  allowlist that permits `opus` as evidence of coverage there. A pin by full Opus model ID is
  unaffected. `CLAUDE_CODE_SUBAGENT_MODEL` without the force ranks below
  both the call and the frontmatter, so it does not affect a pinned call. Read the `env` block,
  `maxEffortLevel`, `modelSettings`, `availableModels`, `fallbackModel` and `modelOverrides` of
  `.claude/settings.json` and `.claude/settings.local.json`, and flag a `CLAUDE_CODE_EFFORT_LEVEL`
  below `medium` or set to `auto` / `unset` (no effort is sent, so the pinned `medium` does not
  apply), a forced subagent model that is not an Opus model (the alias `opus` or an Opus model
  ID) or is an Opus model the allowlist blocks, a force without `CLAUDE_CODE_SUBAGENT_MODEL`
  (subagents then run on the main conversation's model), an `ANTHROPIC_DEFAULT_OPUS_MODEL` not
  identifiable as Opus, and an Opus pin, forced subagent model or Opus failover entry whose ID
  `modelOverrides` maps to a value not identifiable as Opus — whenever `modelOverrides` has an
  entry for an ID, judge the mapped value instead of the ID (an ID containing `claude-opus-`,
  such as `us.anthropic.claude-opus-4-8`, is identifiable; name a non-Opus model ID as what the
  pin actually runs on, unless for an `opus` alias pin the parent conversation is already Opus,
  and flag a value such as an ARN or a deployment name as not confirmable as Opus, stating that
  assumption as for a `"default"` failover entry; `availableModels` is checked against the
  Anthropic model ID, never the mapped value, and an `ANTHROPIC_DEFAULT_OPUS_MODEL` value the
  verdict's `availableModels` does not permit is not flagged, since the redirect does not take
  effect); with `ANTHROPIC_DEFAULT_OPUS_MODEL` unset, or set to a value the verdict's
  `availableModels` does not permit, which built-in ID backs `opus` (or, when the allowlist
  blocks it, which allowed Opus version replaces it) is decided outside `.claude/` (by the
  provider and the Claude Code version), so any `modelOverrides` entry mapping an Opus model ID
  to a value not identifiable as Opus makes an `opus` alias pin
  "not verified"; a `maxEffortLevel` below `medium`,
  globally or for an Opus model, an effective failover chain containing a non-Opus entry (name
  that entry as the model that would actually run; a `"default"` entry is flagged as not
  confirmable as Opus, since the default model is chosen outside `.claude/`, and the report
  states that assumption), and an `availableModels` that does not permit a pinned Opus value —
  check each value itself, every Opus pin's (a frontmatter `model:` may be a full model ID; the
  Agent call's `model` parameter takes aliases only) and a forced `CLAUDE_CODE_SUBAGENT_MODEL`: it
  is covered only when some entry (a family, a version prefix or a full model ID) permits it, or
  when it is the `opus` alias and the substitution above applies; a blocked full Opus model ID
  gets no same-family substitution and falls back to `CLAUDE_CODE_SUBAGENT_MODEL` (if allowed),
  then to the main conversation's model, so another allowed Opus ID does not count as coverage —
  flag it, naming the fallback (a Sonnet main conversation, say) as what actually runs: in
  `settings.json` it defeats the pins for everyone who clones the repo, in `settings.local.json`
  for that user. Give two verdicts: the shared one, judged from `settings.json`'s
  `availableModels` alone — what every clone gets, so flag it when it blocks a pin even if
  `settings.local.json` adds an Opus entry — and the current user's, judged from the two files'
  lists merged, as Claude Code merges the arrays of non-managed scopes. Apply the per-value check
  above to both. If neither file defines the key, there is no restriction and nothing is flagged.
  `fallbackModel` is not merged: the highest-precedence file that defines it supplies the whole
  chain. The shared verdict uses `settings.json`'s chain filtered by `settings.json`'s
  `availableModels` alone; the current user's uses `settings.local.json`'s chain if it defines
  one, else `settings.json`'s, filtered by the two files' merged `availableModels`. If neither
  file defines it, nothing fails over to another model and nothing is flagged.
  `ANTHROPIC_DEFAULT_OPUS_MODEL` follows the same split: the shared verdict uses the value in
  `settings.json`'s `env` with `settings.json`'s `availableModels` alone; the current user's
  uses the value from the higher-precedence file that defines it, with the merged
  `availableModels`. `modelOverrides` splits the same way: the shared verdict uses
  `settings.json`'s alone; the current user's uses `settings.local.json`'s mapping for a key
  it defines, and when both files define `modelOverrides`, judges a key only `settings.json`
  maps both with and without that mapping, since how the two objects combine is undocumented
  — covered only when both are, else "not verified"; when only one file defines it, that
  file's applies. If step 0 excluded
  either file, do not read it for this check; report this part — the `availableModels`,
  `fallbackModel` and `modelOverrides` checks included — as "not verified (excluded by the
  user)". The same variables and keys set in the user's shell, `--settings`, the
  `--fallback-model` flag, or user-level or
  managed settings lie outside `.claude/` and are not audited; the report states that its coverage
  verdicts assume they are unset, rather than marking every check unverified. A frontmatter value
  the call overrides does not count as coverage. `subagent_type: "fork"` ignores both parameters
  and inherits the caller's, so a fork launched from the main conversation after the hand-off does
  not count as a pin. Flag a judgment step left in the main conversation, a call whose effective
  model is not `opus` (an opus-pinned agent called with `model: "sonnet"`, say), a call whose
  effective effort is unset or below `medium` — including one that passes `model` without `effort`
  for an agent whose definition sets no `effort:` (a general-purpose agent, say) — and any note
  claiming the fork's pin covers work after the hand-off.

## Output format

Use the investigation categories above as headings. For each item write:

- **Findings** (what the issue is / "none" if nothing to report)
- **Recommended fix**
- **Rationale** (why it should be done, citing source evidence or official best practices)
