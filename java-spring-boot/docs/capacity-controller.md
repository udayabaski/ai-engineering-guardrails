# Agent capacity controller

AI coding agents produce changes. Reviewers, CI and deployment absorb them. When producers
outpace consumers, the pull request queue grows without bound, and reviewers start approving just to
clear it. The capacity controller decides how much new agent work may start, from what the
consumers can actually absorb, the way a streaming system applies backpressure.

```
Agent capacity workflow (hourly, read-only)
  -> signals     review demand (rho), CI queue time, change failure rate
  -> pressure    the highest of the three, as a percentage of what the consumers can absorb
  -> state       bands + hysteresis, remembered from the previous run
  -> admission   agent-capacity artifact + job summary; agents read it (tools/review/capacity-status.sh)
```

## Signals

| Signal | Measured | Against |
|---|---|---|
| Review demand, rho = lambda / (c x mu) | Pull requests opened in the last `window_days`, per working day, each weighted by its risk tier's human review minutes (`review_minutes`) | `reviewers` x `review_minutes_per_day` |
| CI queue time | 90th percentile of how long CI jobs waited for a runner in the last 24 hours (a job still queued counts its wait so far) | `ci_queue_target_minutes` |
| Change failure rate | CI runs on pushes to the default branch in the last 14 days that failed, timed out or could not start, out of those that also succeeded; cancelled, skipped and neutral runs say nothing about a change and are not counted. Fewer than `min_main_runs` (5) runs: not counted at all | `change_failure_target` |

Review demand uses the risk tiers ([review-orchestration.md](review-orchestration.md#risk-tiers)):
each pull request's diff is classified, and a very low change (documentation) costs no reviewer time.
That is the connection between risk routing and capacity: routing changes away from humans lowers
rho without adding reviewers. A draft pull request is not counted until it is ready for review. A
diff that cannot be read counts as low (an unknown change gets a human).

For example, the team in the article: ten reviewers with an hour a day each, 20 minutes per review
(medium). 20 pull requests a day is 67%; 80 a day, after AI, is 267%. If half of those 80 are very
low, demand falls to 133%.

## Bands and hysteresis

| Pressure | State | Admission | Agents |
|---|---|---|---|
| below 60% | normal | `open` | normal agent concurrency |
| 60-75% | hold | `hold` | hold current concurrency: no additional parallel work |
| 75-85% | finish | `finish-first` | prioritize finishing existing work |
| 85-100% | throttle | `throttled` | throttle new noncritical tasks |
| above 100% | pause | `paused` | pause new noncritical tasks and drain the backlog |

Going up is immediate. Coming down after throttling is not: the controller keeps throttling while
the pressure is at or above `recovery_below` (70%), opens a recovery window (state `recovering`,
still throttled) when it falls below, restarts the window if the pressure rises again, and resumes
normal concurrency only after `recovery_window_minutes` with every reading below 70%, and at least
`min_recovery_readings` (2) of them. A gap of more than `max_reading_gap_minutes` (180) between
readings restarts the window: the pressure was not observed in between, so it cannot count as
recovered.

A reading on incomplete data (a CI or main-branch query failed; the decision lists it under
`degraded`) may tighten the admission but never relaxes it and does not count toward recovery: the
signal that is missing might be the one that is high. A reading at or above 70% still restarts the
recovery window, and an incomplete reading is not an observation for the gap rule. If the pull request query fails, the run
fails, and the decision goes stale (exit 3) rather than open. A pause and a
resume at 85% and 84% would flip-flop; separate bands do not.

The illustrative day from the article is a test (`CapacityTest`):

| Time | Pressure | State |
|---|---|---|
| 9 AM | 55% | normal |
| 10 AM | 78% | finish (finish existing work first) |
| 11 AM | 92% | throttle |
| 12 PM | 115% | pause |
| 2 PM | 82% | throttle (not below 70%: keep throttling) |
| 3 PM | 68% | recovering (the window opens) |
| 4 PM | 62% | normal (an hour below 70%: resume) |

## For agents

`AGENTS.md` tells agents to check capacity before starting a new noncritical task:

```sh
tools/review/capacity-status.sh        # prints the decision; exit 0 open or hold, 10 finish-first,
                                       # 11 throttled, 12 paused, 3 no decision or a stale one
```

Fixes for failing builds and production incidents are not throttled. Exit 3 means there is no
decision to follow: none yet, `gh` failed, or the latest one is older than `CAPACITY_MAX_AGE_HOURS`
(3; the controller runs every hour, every day). Treat capacity as unknown and ask a human. Only runs
on the default branch count, so a test run from a feature branch never becomes the decision. The exit codes let a hook or an orchestrator enforce the decision; the instruction alone
is advisory, like the risk policy's advisory mode.

## Running it

The `Agent capacity` workflow (`.github/workflows/capacity.yml`) runs hourly and on demand (Actions, Agent capacity, Run workflow). It needs no secret: the default token reads pull
requests and workflow runs. Its decision is the `agent-capacity` artifact (kept 30 days) and the run
summary, which shows the state, the pressure, each signal and the last readings. Locally:

```sh
tools/review/review.sh capacity --input input.json --out target/capacity [--state previous.json]
```

The input lists pull requests (number, created_at, state, draft, diff file), CI runner waits in
seconds and main-branch run conclusions; the workflow's "Read the signals" step builds it.

## Calibrate

Every number in `guardrails.yaml` `capacity` is illustrative. Start with the team's real review
time per day and the minutes each tier actually takes, watch the readings for a few weeks, and then
tune the bands. Limits:

- **mu is configured, not measured.** The controller does not yet learn review speed from history.
- **CI queue time covers the last 24 hours of CI runs**, and the change failure rate uses CI results
  on the default branch as a proxy for failed changes, so an infrastructure failure (a registry
  outage) counts as a failed change; a deployment failure signal would be better.
- **Diffs are fetched only for pull requests inside the demand window**, up to 1,000 pull requests;
  a diff too large for the API counts as low. Each run makes roughly one API call per pull request
  in the window plus one per CI run in the last 24 hours. The window comes from the harness
  (`review.sh capacity --print-window`), so the workflow and the controller agree on it.
- **Admission is advisory.** Agents are told; nothing stops a person from starting more work. An
  orchestrator that launches agents can enforce it with the status script's exit code.
