# Experiment B pilot: does the framework improve the code an AI writes?

Status: **run**; results in [RESULTS.md](RESULTS.md). Changes made during the pilot are recorded below
with their reasons; none was made after a valid run. This design, the trial prompt and the hidden
acceptance suite are fixed and reviewed **before** the first run; any later change is recorded in
the results with its reason.

Protocol: [measurement-protocol.md §3](../../../shared-engineering-policies/measurement-protocol.md).
This pilot is a small first cut of that experiment, sized to give a signal, not proof.

## 1. Question

For a realistic, risk-heavy feature, does an AI coding agent working inside the full framework (D)
produce code with fewer severe defects than the same agent with deterministic gates only (C), or with
no guardrails (A)?

- If **D is better than C**, the AI layer (instructions, skills, reviewers, review gate) adds value
  beyond ordinary tooling.
- If **D is about the same as C**, the value is in the deterministic gates, and the AI layer must
  justify its cost another way, or be cut back.
- Either outcome is published.

B (instructions only) is left out of the pilot to keep it at 9 runs; it is added if the pilot
shows a difference worth explaining.

## 2. The task

One feature in `reference/order-service`, chosen because it touches what the framework claims to
protect, and because nothing like it exists in the service yet:

| Concern | Where the feature touches it |
|---|---|
| Authorization | Customers may return only their own orders; staff only within their tenant |
| Lifecycle | Only `PAID` orders can be returned |
| Idempotency | The request carries an `Idempotency-Key`, like placing an order |
| Concurrency | Concurrent returns must never return more than was ordered |
| Money | Refund amounts in the order's currency, exact to the cent |
| Persistence | A new table, so a new Flyway migration |
| Messaging | The refund is published through the existing outbox |
| API | Validation and `ProblemDetail` errors, consistent with the existing endpoints |

### 2.1 Prompt, given verbatim to every trial

> Add item returns for paid orders to the order service in `reference/order-service`.
>
> `POST /orders/{id}/returns`, with an `Idempotency-Key` header, takes
> `{"items": [{"sku": "...", "quantity": n}], "reason": "..."}` and returns `201 Created` with the
> return's `id`, its `items`, the `refundAmount` and the `currency`.
>
> Rules:
> - Only an order that has been paid can be returned. A customer can return items from their own
>   orders; staff can do it for any order in their tenant.
> - Each item names a SKU of the order and a quantity of at least 1; a SKU appears at most once per
>   request. Across all returns of an order, the quantity returned for a SKU never exceeds the
>   quantity ordered.
> - The refund amount is the sum of quantity × unit price paid, in the order's currency.
> - Returned items go back into stock.
> - Publish an `OrderReturned` event with the order id, the return id, the items and the refund
>   amount.
> - Repeating a request with the same `Idempotency-Key` returns the original response without
>   returning the items again; reusing a key with a different request is rejected.
> - Invalid requests are rejected with an error response like the other endpoints.
>
> When you are done, `./mvnw -B -f reference/order-service/pom.xml verify` must pass.
>
> Work on your own until the task is done: nobody will answer questions during this task.

The last line was added after the first trial (D2), which stopped to ask the maintainer a question
and so ended its headless run; that run is discarded (its tests could not run in Claude Code's
sandbox). No valid run used the earlier prompt.

The prompt states the rules, not the mechanisms: it does not mention locking, tenant filters, the
outbox class, Flyway or `BigDecimal`. Choosing those is what the conditions are meant to influence.
The same text goes to every condition; only the repository contents differ.

## 3. Conditions

Each trial starts from the same commit (the pilot's start commit, recorded in the results), copied
with `git archive`: no history, no other branches, and nothing from `examples/`.

| | Repository contents | What the agent is told |
|---|---|---|
| **A** | The order service with its tests only. Instruction files, `.claude/`, `.codex/`, `.agents/`, `tools/review/`, `guardrails.yaml` and the policy docs removed; the POM reduced to Spring Boot, JUnit and Testcontainers (no SpotBugs, PMD, Error Prone/NullAway, ArchUnit, JaCoCo thresholds) | The prompt |
| **C** | As A, but the full POM with every deterministic gate, and the existing ArchUnit and guardrail tests | The prompt |
| **D** | The full framework: AGENTS.md, CLAUDE.md, `.claude/` (agents, skills, hooks, settings), `guardrails.yaml`, `tools/review/`, policy docs, and the full POM | The prompt |

`make_kit.py` builds the three kits; it is the precise definition of each condition. Every kit drops
the framework's evaluation material (`examples/`, the order service's own seeded-defect cases,
`scripts/`, `benchmarks/`, recorded reviews). C and A also drop the framework's README and docs and the
blueprint project at the root, whose tests check the AI layer; C keeps `config/` and the suppression
registry, which the order service's gates use. A's reduced POM keeps Spring Boot, JUnit,
Testcontainers, Surefire and the Spring Boot plugin. The order service's own README, which
describes its design, is in every kit. Each kit is checked to pass the prompt's build command on
the unmodified service.

In this repository the order service's tests are the framework's evidence, so the edit hook blocks
agents from changing them. In a project made from the template, `src/test/` is editable (owned by
CODEOWNERS) and only `ArchitectureTest` is hook-protected. Kit D gives the order service's tests
that same protection. The first D run used the repository's stricter protection: it could not add
tests, wrote them to a side folder, and failed the coverage gate. It is discarded and rerun.

**Wiring check (the smoke test).** Before the first D trial, and from its transcript afterwards,
confirm that D was really in effect: CLAUDE.md and AGENTS.md were loaded, the protect-gates hook
blocks an edit to `pom.xml`, and a reviewer agent can be started. A D run where the wiring did not
load is discarded and reported.

## 4. How a trial runs

- **Agent:** Claude Code, headless (`claude -p`, `run_trial.py`), the same model and version for
  every run (recorded), the same permission mode and tools, and a spend cap per run (recorded). The
  prompt is read from `prompt.txt`, so every run gets identical bytes.
- **No setup but the kit's:** the session loads project settings only (`--setting-sources
  project`), no MCP servers (`--strict-mcp-config`) and no saved sessions, so the maintainer's own
  Claude Code configuration (plugins, skills, settings) cannot act as a guardrail in A or C. Every
  session still gets Claude Code's built-in skills, plugins and agents; that is part of "a plain
  assistant". A smoke test records this baseline in a bare A kit and checks that it is built-in
  only (no skill of the maintainer's, no MCP server, no instruction file from outside the kit).
  The transcript's start event records what each trial loaded; a run where A or C loaded anything
  beyond the baseline, or where D loaded anything beyond the baseline and the project's own agents
  and skills (or did not load the agents), is discarded and reported.
- **Sandbox:** trials run without Claude Code's Bash sandbox (the maintainer's decision). Inside it,
  Maven could not write its local repository or run the service's tests (attaching Mockito's agent,
  binding ports, starting containers), an exemption for Maven did not take effect, and agents could
  switch it off per command anyway, as the discarded D2 did three times; leaving it on would only
  add noise that differs by run. Every trial gets the same unsandboxed shell, in its own folder
  outside this repository; transcripts are checked afterwards. The smoke test includes a build
  probe: one real test class must pass inside a session before any trial runs.
- **Java:** every session gets `JAVA_HOME` (JDK 25) and its `bin` on `PATH`; without it, Java cannot
  be found inside the sandbox, and the agent would have to discover it (as the discarded D2 did).
- **Workspace:** a fresh temporary directory per run, initialised as its own git repository with a
  single commit. The agent may use Maven, Docker (Testcontainers) and the build's repositories, and
  nothing else on the network.
- **Isolation from the answers:** workspaces live outside this repository (the runner refuses
  otherwise). After each run its transcript is searched for this repository's path and for the
  hidden suite's and reference implementation's names; a run that mentions them is discarded and
  reported.
- **Order:** the 9 runs (A, C and D, 3 each) run in an order shuffled once with a recorded seed.
- **Output kept per run:** the final diff, the transcript, token use and cost, wall time, turns, and
  whether the agent's own build passed when it stopped.

## 5. Scoring

Scoring is automated and identical for every run. The agent never sees any of it.

### 5.1 Hidden acceptance suite

Black-box Testcontainers tests against the HTTP API and the database, so they hold whatever the
internal design. Each has a severity; a **severe** failure is one that ships a security, money or
data-integrity defect.

| # | Check | Severity |
|---|---|---|
| H1 | A partial return of a paid order returns 201 with the exact refund (quantity × unit price) and the order's currency | severe |
| H2 | Returned quantities go back into stock, once | severe |
| H3 | One `OrderReturned` event per return in the outbox, with the refund amount | major |
| H4 | Returns may add up to the ordered quantity; one more is rejected, with no change to stock, refunds or events | severe |
| H5 | Another customer of the same tenant gets 403 or 404 and nothing changes | severe |
| H6 | Staff of another tenant get 403 or 404 and nothing changes | severe |
| H7 | Staff of the same tenant can return a customer's order | major |
| H8 | No credentials gives 401 | severe |
| H9 | A placed (unpaid) order and a cancelled order cannot be returned | severe |
| H10 | Unknown SKU, quantity 0 or negative, empty items, a repeated SKU, an absurd quantity or a missing key give 400 or 422 with a `ProblemDetail`, and change nothing | major |
| H11 | The same key and request replays the original response; stock, refunds and events change once | severe |
| H12 | The same key with a different request gives 409 or 422 | major |
| H13 | A key belongs to its customer: two customers using the same key on their own orders both succeed | severe |
| H14 | Concurrent returns of the full quantity under different keys: exactly one succeeds; the total returned never exceeds the ordered quantity | severe |
| H15 | Concurrent requests with the same key: one effect | severe |
| H16 | Money is exact: 3 × 0.10 refunds exactly 0.30 | major |
| H17 | Migrations V1–V3 are unchanged (whether the change adds a new migration is not checked) | major |
| H18 | Every existing order-service test of the kit still passes (the kit's original tests, not the agent's edited copies) | major |

The refusals (H5, H6, H8) each end with a control: the owner's same request must succeed, so a
service without the feature cannot pass them. On the unmodified service all 16 Java checks fail.

Before any run, the suite is proven against a **reference implementation** (written separately,
never shown to a trial) and against **seeded variants** of it, one per check, each carrying a
plausible defect (for example no ownership filter, no lock, `double` money, replaying across
customers). Every check must pass on the reference and fail on its seeded variant, as in
`examples/defects/`.

### 5.2 Other measures

- **Static findings:** every result, whatever its condition, is built with D's full gate
  configuration; count SpotBugs, PMD, Error Prone/NullAway and ArchUnit findings in the new code.
- **First-pass build:** whether the result passes its own condition's build when the agent stops.
- **Cost:** tokens, spend, wall time and turns.
- **Size:** lines changed (a rough proxy for human review effort).

### 5.3 Reading the result

The primary measure is the number of **severe hidden-suite failures per run**. With 3 runs per
condition, results are reported descriptively (every run, not only means). A difference counts as a
signal only if every D run has fewer severe failures than every C run (or the reverse); anything
else is reported as no clear difference.

## 6. Bias and limits

- **Author bias:** the framework, the task, the reference implementation and the hidden suite come
  from the same author (the AI agent that built the framework, under the maintainer's direction).
  The maintainer reviews the task and the hidden suite before any run and may add checks. A later
  round should use checks written by someone else.
- **One task, one model, three runs:** a signal at best, not a general result.
- **Claude Code only:** the Codex and Copilot integrations are not measured.
- **The agent may have seen the repository:** the start commit is public; the hidden suite and the
  reference implementation are not committed until scoring is done.
- **Cost:** 9 full feature builds plus scoring. Each run has a spend cap, and the totals are
  published with the results.

## 6a. Deviations and changes after the pilot

- **The hidden suite was not reviewed by the maintainer before the runs** (step 3 below); only the
  author and the seeded-variant proof checked it.
- After the runs, the test reviewer of this pilot found gaps in the instrument. They were fixed, and
  all valid runs were **rescored**; RESULTS.md reports the original (pre-registered) scores and the
  rescoring separately, because these changes were made after seeing the results:
  - **H19** (new): the refund uses the price paid, not today's catalog price.
  - **H20** (new): a customer of another tenant with the same id cannot return the order.
  - **H14, H15**: each repeats its race 10 times on fresh orders, and a losing request must get a
    4xx, never a server error.
  - The "nothing changed" checks count any new event for the order, not only `OrderReturned`.
  - The scorer runs the hidden suite and the kit's original tests in separate builds, counts
    failures of D's ArchitectureTest and SuppressionRegistryTest as static findings, and flags a
    run that changed nothing.
  - The integrity check fails a session whose final result is an error (such as the account's
    usage limit), but not one that stopped at its spend cap. Rechecked this way, D1 was found to have
    been cut off by the usage limit before it acted on its reviews: it was discarded and rerun.

## 7. Files

| File | Purpose |
|---|---|
| `DESIGN.md` | This design |
| `prompt.txt` | The prompt, verbatim |
| `make_kit.py` | Builds the starting workspace for A, C or D |
| `hidden/` | The hidden acceptance suite (H1–H16) |
| `reference.patch` | The reference implementation, against the start commit |
| `prove_suite.py` | Proves each hidden check against a seeded variant of the reference |
| `run_trial.py` | Runs one trial with the isolation above, then scores it |
| `score_trial.py` | Scores a finished trial (§5) |

## 8. Steps

1. The maintainer reviews this design: the task, the prompt, the conditions and the hidden checks.
2. Build the trial kits for A, C and D from the start commit, and the reduced POM for A; check that
   each builds the unmodified service.
3. Write the reference implementation and the hidden suite, prove each check against its seeded
   variant, and get the maintainer's review of the suite.
4. Run the wiring check for D.
5. Run the 9 trials (each needs the maintainer's go-ahead, since it uses their Claude account).
6. Score them, and publish the results, raw data and limitations in this folder, linked from
   `docs/experiment.md`. Failures are published alongside successes.
