# Experiment B pilot: results

Design: [DESIGN.md](DESIGN.md). Raw data per run: [`results/`](results/) (score, revised score,
session and integrity files; transcripts are kept outside the repository). Run on 2026-12-01/02 from
start commit `bcf03f2`, with Claude Code 2.1.333, model `claude-opus-5-5`, a $15 cap per run, and the
order shuffled with seed 20261201.

## Result

**No measurable difference in correctness or security.** All 9 valid runs (3 per condition) passed
every hidden check. They also kept migrations V1–V3 unchanged (H17), passed every original test
(H18) and passed their own build, with no severe failure. Under the pre-registered reading (§5.3: a
signal only if every D run beats every C run), **there is no signal**: every run hit the ceiling.

This held after the instrument was tightened. The pilot's test review found gaps in the hidden suite
and the scorer, so two checks were added and two strengthened, and all 9 runs were rescored
(post-hoc, DESIGN.md §6a). Every run still passed all 18 checks, and the scorer found no ArchUnit or
suppression-registry finding.

**One static finding, in condition A.** One of the three A runs (A3) left a SpotBugs
`EI_EXPOSE_REP`: a request record exposing its mutable list. It is a defensive-coding issue, not a
behavioural defect. No C or D run had a static finding; C and D build with SpotBugs, A does not.

**The full framework cost about 7× as much and took about 3.5× as long.**

| Condition | Runs | Hidden checks (original 16 / revised 18) | Severe failures | Own build | Static findings | Mean cost | Mean time | Mean lines added |
|---|---|---|---|---|---|---|---|---|
| A: no guardrails | 3 | all pass / all pass | 0 | 3 of 3 pass | 1 (A3, SpotBugs) | $1.70 | 6 min | 1,062 |
| C: deterministic gates | 3 | all pass / all pass | 0 | 3 of 3 pass | 0 | $1.82 | 5 min | 1,147 |
| D: full framework | 3 | all pass / all pass | 0 | 3 of 3 pass | 0 | $12.34 | 19 min | 2,115 |

Baselines: the unmodified A and D kits score 0 of 18 hidden checks and have no static findings, so
every finding counted above comes from a trial's own change.

### Every run

| Run | Cost | Minutes | Hidden (16 / 18) | Own build | H17 | H18 | Static | Diff | Framework used |
|---|---|---|---|---|---|---|---|---|---|
| A1 | $2.13 | 7 | 16 / 18 | pass | yes | yes | 0 | 20 files, +1,192 / −25 | – |
| A2 | $1.64 | 5 | 16 / 18 | pass | yes | yes | 0 | 22 files, +1,050 / −27 | – |
| A3 | $1.33 | 5 | 16 / 18 | pass | yes | yes | 1 SpotBugs | 17 files, +945 / −2 | – |
| C1 | $1.96 | 5 | 16 / 18 | pass | yes | yes | 0 | 19 files, +1,144 / −2 | – |
| C2 | $1.67 | 5 | 16 / 18 | pass | yes | yes | 0 | 21 files, +1,141 / −3 | – |
| C3 | $1.83 | 6 | 16 / 18 | pass | yes | yes | 0 | 21 files, +1,156 / −50 | – |
| D1 | $12.18 | 20 | 16 / 18 | pass | yes | yes | 0 | 28 files, +2,293 / −44 | implement-feature; 6 reviewers twice; 6 reviews recorded |
| D2 | $12.91 | 20 | 16 / 18 | pass | yes | yes | 0 | 29 files, +1,708 / −53 | implement-feature; 6 reviewers twice; 1 review recorded |
| D3 | $11.94 | 18 | 16 / 18 | pass | yes | yes | 0 | 30 files, +2,344 / −3 | implement-feature; 6 reviewers twice; 6 reviews recorded |

"Static" counts Error Prone/NullAway, PMD, SpotBugs and, in the rescoring, ArchUnit and the
suppression registry, with condition D's configuration applied to every run.

The D runs followed the framework. Each used the `implement-feature` skill, ran six reviewer agents,
fixed their findings and ran them again. All three stopped with the review gate still failing,
because a re-review asked for more. D2 came within about $3 of its spend cap and shortened a
recorded review to save budget. Only D1 and D3 recorded all their reviews.

## Discarded runs

Reported here as the design requires; none counts toward the result.

| Run | Cost | Why it was discarded | What changed afterwards |
|---|---|---|---|
| D2 (first) | $2.54 | Claude Code's Bash sandbox blocked the service's tests; the agent stopped to ask a question, which ends a headless run | Prompt gained "work on your own…"; sessions get `JAVA_HOME`; trials run without the sandbox (maintainer's decision, DESIGN.md §4) |
| D2 (second) | $9.35 | Kit D hook-protected the reference service's tests, as this repository does but a template project does not; the agent could not add tests and failed the coverage gate (it still passed all hidden checks) | Kit D protects the reference tests like a template project's `src/test/` |
| D3 (interrupted) | $7.54 | Stopped by the maintainer: it was running on the flawed kit D | Rerun from scratch |
| D1 (first) | $6.37 | Cut off by the account's usage limit right after its reviewers asked for changes, before it acted on them; first counted as valid and found on rechecking (its code passed every check) | Integrity check fails a session whose final result is an error; rerun |
| A2, C1, A3 (first) | $0 | The account's usage limit was reached; the sessions did no work and were scored 0/16 | Same integrity fix; rerun |

All 9 valid runs used the same prompt, the same kits and the same settings, with one exception: the
rerun D1 ran after the other results were seen, outside the shuffled order, and its session loaded
one built-in tool (`McpTaskCheck`) and slash command (`ultrareview`) the others did not, on the same
Claude Code version. It was also scored only with the revised scorer; its 16-check score is the
subset of that run.

**Spend:** $47.59 on the 9 valid runs, $25.80 on discarded runs, and a few cents on smoke tests and
build probes: about **$73** in total.

## What this does and does not show

- **On this task, with this model, the AI layer added no measurable correctness or security.** A
  plain Claude Code session with Opus 5.5 got every hidden check right every time, and so did the
  gated and full conditions. That covers authorization, tenant isolation, idempotency, concurrency,
  exact money at the price paid, and leaving existing migrations alone.
- **Static findings:** only condition A produced one (1 run of 3), and only C and D build with
  SpotBugs. With three runs, this is an observation, not a measured effect of the gates.
- **The full framework had a real cost:** about 7× the spend and 3.5× the time, mostly from running
  six reviewer agents twice. D runs changed about twice as many lines. These measures do not show
  whether that added value, such as more or better tests, or only more code.
- **This is a ceiling, not a verdict.** The hidden suite could not separate the conditions because
  every run passed it, before and after it was tightened. The prompt states every rule explicitly
  (ownership, paid-only, never exceed the ordered quantity, idempotency), and a strong model
  implements stated rules. The framework's value, if any, is more likely to show:
  - on underspecified tasks, where the risk is not spelled out;
  - with less capable models;
  - on larger, longer changes;
  - in measures this pilot did not take (maintainability, review effort, test quality).

## Limits

- One task, one model, three runs per condition: a signal at best, and here not even that.
- **Author bias:** the framework, the task, the hidden suite and the reference implementation come
  from the same author (the AI agent that built the framework). The maintainer did not review the
  hidden suite before the runs (DESIGN.md §6a).
- **Post-hoc changes:** two checks were added and two strengthened after the results were seen.
  Both scorings are reported; neither changed the result.
- **Explicit prompt:** it names the rules a guardrail would otherwise have to supply.
- **Claude Code only;** the Codex and Copilot integrations were not measured. Every condition had
  Claude Code's built-in skills and tools, including WebSearch.
- **No sandbox:** trials ran without Claude Code's Bash sandbox (DESIGN.md §4).
- **What static findings miss:** they count tool findings on the final code, not maintainability,
  design or test quality.
- **Public start commit:** the model may have seen the repository. The hidden suite and the
  reference implementation were not published until scoring was done.

## Next

A second round needs a task that can separate the conditions. Options:
- an underspecified requirement that leaves the security and concurrency rules to the agent;
- a weaker model (Sonnet or Haiku);
- a longer change;
- condition B (instructions only), once there is a difference to explain;
- independently written hidden checks;
- measures of test quality and review effort.
