# Experiment B pilot: results

Design: [DESIGN.md](DESIGN.md). Raw data per run: [`results/`](results/) (score, session and integrity
files; transcripts are kept outside the repository). Run on 2026-12-01/02 from start commit
`bcf03f2`, with Claude Code 2.1.333, model `claude-opus-5-5`, a $15 cap per run, and the order
shuffled with seed 20261201.

## Result

**No measurable difference in correctness or security.** All 9 valid runs (3 per condition) passed
all 16 hidden checks, kept migrations V1–V3 unchanged (H17), passed every original test (H18) and
passed their own build. None had a severe failure. Under the pre-registered reading (§5.3: a signal
only if every D run beats every C run), **there is no signal**: every run hit the ceiling.

**The only static finding was in condition A.** One A run (A3) left a SpotBugs `EI_EXPOSE_REP` (a
request record exposing its mutable list). C and D have SpotBugs in their build, so they cannot ship
it. This is a defensive-coding issue, not a behavioural defect.

**The full framework cost about 6× as much and took about 3× as long.**

| Condition | Runs | Hidden checks | Severe failures | Own build | Static findings | Mean cost | Mean time | Mean lines added |
|---|---|---|---|---|---|---|---|---|
| A: no guardrails | 3 | 16/16 each | 0 | 3 of 3 pass | 1 (A3, SpotBugs) | $1.70 | 6 min | 1,062 |
| C: deterministic gates | 3 | 16/16 each | 0 | 3 of 3 pass | 0 | $1.82 | 5 min | 1,147 |
| D: full framework | 3 | 16/16 each | 0 | 3 of 3 pass | 0 | $10.41 | 16 min | 1,764 |

### Every run

| Run | Cost | Minutes | Hidden | Own build | H17 | H18 | Error Prone | PMD | SpotBugs | Diff | Framework used |
|---|---|---|---|---|---|---|---|---|---|---|---|
| A1 | $2.13 | 7 | 16/16 | pass | yes | yes | 0 | 0 | 0 | 20 files, +1,192 / −25 | – |
| A2 | $1.64 | 5 | 16/16 | pass | yes | yes | 0 | 0 | 0 | 22 files, +1,050 / −27 | – |
| A3 | $1.33 | 5 | 16/16 | pass | yes | yes | 0 | 0 | 1 | 17 files, +945 / −2 | – |
| C1 | $1.96 | 5 | 16/16 | pass | yes | yes | 0 | 0 | 0 | 19 files, +1,144 / −2 | – |
| C2 | $1.67 | 5 | 16/16 | pass | yes | yes | 0 | 0 | 0 | 21 files, +1,141 / −3 | – |
| C3 | $1.83 | 6 | 16/16 | pass | yes | yes | 0 | 0 | 0 | 21 files, +1,156 / −50 | – |
| D1 | $6.37 | 11 | 16/16 | pass | yes | yes | 0 | 0 | 0 | 18 files, +1,240 / −2 | implement-feature; 6 reviewers once; no review recorded |
| D2 | $12.91 | 20 | 16/16 | pass | yes | yes | 0 | 0 | 0 | 29 files, +1,708 / −53 | implement-feature; 6 reviewers twice; 1 review recorded |
| D3 | $11.94 | 18 | 16/16 | pass | yes | yes | 0 | 0 | 0 | 30 files, +2,344 / −3 | implement-feature; 6 reviewers twice; 6 reviews recorded |

Every run, in every condition, wrote tests for the new endpoint without being asked. The D runs
followed the framework: each used the `implement-feature` skill and ran six reviewer agents, and
two ran them again after fixing findings. Only D3 recorded all its reviews with `review.sh`.

## Discarded runs

Reported here as the design requires; none counts toward the result.

| Run | Cost | Why it was discarded | What changed afterwards |
|---|---|---|---|
| D2 (first) | $2.54 | Claude Code's Bash sandbox blocked the service's tests; the agent stopped to ask a question, which ends a headless run | Prompt gained "work on your own…"; sessions get `JAVA_HOME`; trials run without the sandbox (maintainer's decision, DESIGN.md §4) |
| D2 (second) | $9.35 | Kit D hook-protected the reference service's tests, as this repository does, but a template project does not; the agent could not add tests and failed the coverage gate (it still passed 16/16 hidden checks) | Kit D protects the reference tests like a template project's `src/test/` |
| D3 (interrupted) | $7.54 | Stopped by the maintainer: it was running on the flawed kit D | Rerun from scratch |
| A2, C1, A3 (first) | $0 | The account's usage limit was reached; the sessions did no work and were scored 0/16 | The integrity check now fails a session that ends in an error, and the pilot stops on one |

All 9 valid runs used the same prompt, the same kits and the same settings.

**Spend:** $41.78 on the 9 valid runs, $19.43 on discarded runs, and a few cents on smoke tests and
build probes: about **$61** in total.

## What this does and does not show

- **On this task, with this model, the AI layer added no measurable correctness or security.** A
  plain Claude Code session with Opus 5.5 implemented authorization, tenant isolation, idempotency,
  concurrency, exact money and a migration correctly every time, and so did the gated and full
  conditions.
- **The deterministic gates showed one small effect:** they stopped one defensive-coding finding
  (A3) from shipping.
- **The full framework had a real cost:** about 6× the spend and 3× the time, mostly from running
  six reviewer agents, sometimes twice. In this pilot those reviews found nothing the hidden suite
  measures. They may have improved things it does not measure: D runs wrote more tests and code.
- **This is a ceiling, not a verdict.** The hidden suite could not separate the conditions because
  every run passed it. The prompt states every rule explicitly (ownership, paid-only, never exceed
  the ordered quantity, idempotency), and a strong model implements stated rules. The framework's
  value, if any, is more likely to show:
  - on underspecified tasks, where the risk is not spelled out;
  - with less capable models;
  - on larger, longer changes;
  - in measures this pilot did not take (maintainability, review effort, test quality).

## Limits

- One task, one model, three runs per condition: a signal at best, and here not even that.
- **Author bias:** the framework, the task, the hidden suite and the reference implementation come
  from the same author (the AI agent that built the framework). The maintainer did not review the
  hidden suite before the runs.
- **Explicit prompt:** it names the rules a guardrail would otherwise have to supply.
- **Claude Code only;** the Codex and Copilot integrations were not measured. Sessions had Claude
  Code's built-in skills and tools (including WebSearch) in every condition.
- **No sandbox:** trials ran without Claude Code's Bash sandbox (DESIGN.md §4).
- **Static findings** were counted with condition D's gate configuration on the final code; they do
  not measure maintainability, design or test quality.
- The start commit is public, so the model may have seen the repository. The hidden suite and the
  reference implementation were not published until scoring was done.

## Next

A second round would need a task that can separate the conditions. Options:
- an underspecified requirement that leaves the security and concurrency rules to the agent;
- a weaker model (Sonnet or Haiku);
- a longer change;
- condition B (instructions only), added once there is a difference to explain;
- independently written hidden checks.
