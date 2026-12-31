# Pin coverage after a hand-off

Read by `audit-claude-config` for its check of the same name.

A `context: fork` skill's `model:` / `effort:` pins cover only the forked run; when it returns, the
main conversation continues on the session's model. For every forked skill, check each step its
hand-off leaves to the main conversation:

- **Judgment** — evaluating a claim, gathering or judging evidence, interpreting a measurement,
  deciding whether a finding holds — must be delegated to an agent whose effective model is `opus`
  and whose effective effort is at least the Effort policy's `medium` baseline.
- **Interactive and mechanical steps** — asking the user, plan approval, `git status` checks, applying
  a verdict an agent returned — may stay unpinned.

## Effective values of a call

An Agent call's `model` / `effort` parameter takes precedence over the agent definition's frontmatter
for that call; otherwise the frontmatter applies. A frontmatter value the call overrides does not
count as coverage. `subagent_type: "fork"` ignores both parameters and inherits the caller's, so a
fork launched from the main conversation after the hand-off is not a pin.

**Flag:**

- a judgment step left in the main conversation;
- a call whose effective model is not `opus` (an opus-pinned agent called with `model: "sonnet"`, say);
- a call whose effective effort is unset or below `medium` — including one that passes `model` without
  `effort` for an agent whose definition sets no `effort:` (a general-purpose agent, say);
- any note claiming the fork's pin covers work after the hand-off.

## Settings that replace or cap them

Read the `env` block, `maxEffortLevel`, `modelSettings`, `availableModels`, `fallbackModel` and
`modelOverrides` of `.claude/settings.json` and `.claude/settings.local.json`. A key neither file
defines restricts nothing and is not flagged.

| Key | Effect | Flag when |
| --- | --- | --- |
| `CLAUDE_CODE_EFFORT_LEVEL` | Replaces the call's `effort` and the frontmatter's `effort:`. With `auto` / `unset`, no effort is sent and the API default applies | Below `medium`, or `auto` / `unset` |
| `CLAUDE_CODE_SUBAGENT_MODEL_FORCE=1` | Ignores the call's `model` and the frontmatter's `model:` and runs `CLAUDE_CODE_SUBAGENT_MODEL` (the main conversation's model when that is unset) | The forced model is not an Opus model (the alias `opus` or an Opus ID), or is one the allowlist blocks; or the force is set without `CLAUDE_CODE_SUBAGENT_MODEL` |
| `CLAUDE_CODE_SUBAGENT_MODEL` without the force | Ranks below both the call and the frontmatter; does not affect a pinned call, except as the fallback of a blocked pin (see `availableModels`) | — |
| `maxEffortLevel`, or per model `modelSettings.<model>.maxEffortLevel` | Caps effort only: a higher effort runs at the cap | Below `medium`, globally or for an Opus model |
| `fallbackModel` | Failover chain (Claude Code v2.1.247 and later), for pinned subagents and forked skills too: the work continues on the first entry that accepts it. Entries `availableModels` does not permit are dropped, `"default"` expands to the default model, and only the first three distinct models count | The effective chain has a non-Opus entry (name it as the model that would run); a `"default"` entry is not confirmable as Opus, since that model is chosen outside `.claude/` — state the assumption |
| `ANTHROPIC_DEFAULT_OPUS_MODEL` (in `env`) | Sets what the `opus` alias resolves to, for every `opus` alias counted as Opus: a frontmatter `model: opus`, a call's `model: "opus"`, a forced `CLAUDE_CODE_SUBAGENT_MODEL=opus`, an `opus` failover entry. Not for a full-ID pin. With `availableModels` set it cannot point an allowed alias outside the list | The value is not identifiable as Opus. Not flagged when the verdict's `availableModels` does not permit it: the redirect then has no effect |
| `modelOverrides` | Replaces an Anthropic model ID with the string sent to the provider; nothing checks that the value belongs to the key's family | See "`modelOverrides`" |
| `availableModels` | Allowlist; blocks any Opus pin whose value it does not permit, not only when it permits no Opus model | See "`availableModels`" |

**Identifiable as Opus** means an ID containing `claude-opus-` (`us.anthropic.claude-opus-4-8`, say). A
non-Opus model ID is named as what the pin actually runs on, unless, for an `opus` alias pin, the
parent conversation is already Opus. An ARN or a deployment name is "not confirmable as Opus": state
that assumption.

### `availableModels`

Check each value itself: every Opus pin's (a frontmatter `model:` may be a full model ID; the call's
parameter takes aliases only) and a forced `CLAUDE_CODE_SUBAGENT_MODEL`. A value is covered only when
some entry (a family, a version prefix or a full model ID) permits it, or when it is the `opus` alias
and the substitution below applies. It is checked against the Anthropic model ID, never against a
value `modelOverrides` maps to.

- **What a blocked pin runs on**: `CLAUDE_CODE_SUBAGENT_MODEL` if that is allowed, else the main
  conversation's model (the calling subagent's, when nested). The same holds for a frontmatter pin, a
  call parameter and a forked skill's `model: opus`. Flag it, naming that fallback as what actually
  runs.
- **Substitution**: on the Anthropic API and Claude Platform on AWS only, a blocked `opus` alias is
  replaced by the latest Opus version the allowlist permits, so coverage holds there. On Amazon
  Bedrock, Google Cloud's Agent Platform, Microsoft Foundry and other providers it falls back like any
  other blocked value.
- A blocked **full Opus model ID** gets no same-family substitution, so another allowed Opus ID does
  not count as coverage.
- When the allowlist permits only specific Opus versions and not the `opus` alias (a version prefix or
  a full ID also disables the `opus` family wildcard), report an `opus` pin as covered only on the
  Anthropic API and Claude Platform on AWS.

### `modelOverrides`

It applies to every ID an Opus pin resolves to: the ID behind the `opus` alias
(`ANTHROPIC_DEFAULT_OPUS_MODEL`'s value when that redirect takes effect, otherwise the built-in Opus
ID, or its substitute when the allowlist blocks that), a full-ID Opus pin, a forced
`CLAUDE_CODE_SUBAGENT_MODEL`, and an Opus failover entry.

- Whenever it has an entry for such an ID, judge the mapped value instead of the ID, and flag a value
  not identifiable as Opus.
- With `ANTHROPIC_DEFAULT_OPUS_MODEL` unset, or set to a value the verdict's `availableModels` does not
  permit, which built-in ID backs `opus` (or which allowed version replaces it) is decided outside
  `.claude/`. Any entry mapping an Opus ID to a value not identifiable as Opus then makes an `opus`
  alias pin "not verified".

### Providers other than the Anthropic API

When Claude Code cannot tell the parent conversation's model family (an Amazon Bedrock ARN it cannot
look up, say), an `opus` alias pin runs on the parent conversation's model, so it is Opus only when
the parent is. A pin by full Opus model ID is unaffected. Report an alias pin as covered there only
when the audited `ANTHROPIC_DEFAULT_OPUS_MODEL` is identifiable as Opus and the verdict's
`availableModels` permits it (or there is no allowlist). Otherwise state the assumption — covered on
the Anthropic API, not verified on other providers — and never take an allowlist that permits `opus`
as evidence of coverage there.

## Two verdicts

Give a **shared** verdict (what every clone gets) and the **current user's**. A pin the shared settings
block is flagged even if `settings.local.json` lifts the block.

| Key | Shared verdict | Current user's verdict |
| --- | --- | --- |
| `availableModels` | `settings.json`'s list alone | The two files' lists merged, as Claude Code merges the arrays of non-managed scopes |
| `fallbackModel` | `settings.json`'s chain, filtered by `settings.json`'s `availableModels` | `settings.local.json`'s chain if it defines one, else `settings.json`'s — not merged — filtered by the merged `availableModels` |
| `ANTHROPIC_DEFAULT_OPUS_MODEL` | `settings.json`'s value, with `settings.json`'s `availableModels` | The higher-precedence file's value, with the merged `availableModels` |
| `modelOverrides` | `settings.json`'s alone | When only one file defines it, that file's. When both do: `settings.local.json`'s mapping for a key it defines; a key only `settings.json` maps is judged both with and without that mapping, since how the two objects combine is undocumented — covered only when both are, else "not verified" |

## What the report states

- If step 0 excluded either settings file, do not read it for this check: report this part, the
  `availableModels`, `fallbackModel` and `modelOverrides` checks included, as "not verified (excluded
  by the user)".
- The provider, the parent conversation's model and the Claude Code version are chosen outside
  `.claude/`. The same variables and keys can also be set in the user's shell, `--settings`, the
  `--fallback-model` flag, or user-level or managed settings, which are not audited. State that the
  verdicts assume those are unset, rather than marking every check unverified.
