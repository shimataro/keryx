# Acting on a review report

Read by the main conversation before it acts on the user's follow-up to a `reviewer` report.

## Which findings the user means

A follow-up may name a number, a severity, or a perspective. Accept the obvious variants in whatever
language it arrives in — severity（重要度 / 重大度）, High（高）, #1 / "the first one"（1 番）,
"only the security ones"（セキュリティのものだけ）. Four cases have a fixed answer:

| Case | Rule |
| --- | --- |
| "all the High ones"（High を全部） vs the Needs-confirmation section | Low-confidence findings sit in Needs confirmation whatever their severity and are **not** included; pull them in only by number or by an explicit request for them |
| Two reports in the conversation | Resolve against the **most recent**, and say which finding you are starting on |
| The report has left the context | Do not guess a number — say so and offer to re-run the review |
| Nothing matches the instruction | Say so rather than picking the nearest finding |

## Before fixing

Before fixing a `Medium`- or `Low`-confidence finding — however it was selected (by number, by an
explicit request, or in bulk) — confirm it yourself per `.claude/etc/temporary-instrumentation.md`.
Confirm every selected Medium/Low finding before starting any fix or delegation, so no probe has to
go into a file a fix already changed; then hand `implementer` the recorded evidence, and delegate
nothing for a finding the evidence disproved.

## Fixing and reporting

Delegate heavy implementation to `implementer` and tests to `test-writer`. Finish with a table of
number / finding / outcome (fixed, or not addressed with the reason — a finding the evidence
disproved is "not addressed: disproved by evidence", and one it could neither confirm nor refute is
"not addressed: could not be confirmed", each with what was observed or checked), and if a fix could
affect another perspective, offer to re-run just that one.
