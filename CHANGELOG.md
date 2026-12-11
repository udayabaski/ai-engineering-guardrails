# Changelog

Notable changes, newest first. The format follows [Keep a Changelog](https://keepachangelog.com/);
versions follow [Semantic Versioning](https://semver.org/) (before 1.0, a minor version may break).

## Unreleased

### Added
- `code-reviewer`, a general correctness reviewer that every change under `src/main/` requires
  (`production_code` in `guardrails.yaml`). The specialist rules left 27 of 66 seeded-defect pull
  requests with no AI reviewer; now none. Routing to the owning specialist is unchanged (36% of the
  held-out cases); review calls on the benchmark go from 76 to 142
  ([routing-evaluation.md](java-spring-boot/docs/routing-evaluation.md)). Its verdict counts like
  every other required reviewer's, and like theirs its precision is not measured yet (the recall
  harness asks only each defect's owner). On the pull request that adds the rule, the independent AI
  review plans from the base commit's `guardrails.yaml`, so it does not request `code-reviewer` yet;
  the Review coverage gate reads the pull request's registry and does. Each independent review
  request now names the other reviewers on the change, so `code-reviewer` leaves a topic to its
  specialist when that specialist is listed.
- Quality floors may only rise, now enforced: the review gate compares the quality floors in
  `guardrails.yaml` (line and branch coverage, mutation score, SpotBugs threshold and effort) with
  the merge base and blocks any lower one, whatever the reviews decide, unless a maintainer who is
  not the author approves it for that diff (`/approve-review ... floor quality.<floor>`). Lowering
  a floor in `pom.xml` and `guardrails.yaml` together used to pass every test (found on the demo
  project, ai-guardrails-lab/order-service#8).
- Enforcing the route ([review-orchestration.md](java-spring-boot/docs/review-orchestration.md#enforcing-the-route)):
  the Risk policy job judges the pull request by the base commit's `guardrails.yaml` and harness
  (`review.sh policy --project`), with the pull request's project as data, so a pull request cannot
  relax its own route. `ci.yml` runs again on `pull_request_review` (submitted, dismissed), and the
  gate refuses a skipped review on that event, so an approval or a request for changes always shows.
  With `policy_mode: enforce`, the tier adds to the ruleset's approval count; the count stays at 1,
  because GitHub enforces code-owner review only at 1 or more. `ci.yml` also runs on
  `merge_group` for a merge queue. An approval's or a comment's run waits for the run in progress
  (a dismissal, or a request for changes from an owner, member or collaborator, cancels it), and
  `PlatformCallerTest` requires the triggers and concurrency, so an upgraded pin brings them along.
  The Trivy upload skips a fork's pull request on review events too.
- Platform mode in the generator (`scripts/new-java-project.sh --platform SHA`, standard and
  enterprise profiles): the project's `ci.yml` and `scheduled-scans.yml` call this repository's
  workflows at one full commit SHA on `main` (templates in `scripts/platform/`), and the project is
  copied from that same commit. It keeps no copy of the guardrail workflows. `PlatformCallerTest`
  reads the workflows as parsed YAML and fails the build on a gate that does not need every job or
  run the gate script, a missing, disabled or extra call, a branch, tag or short pin, two pins, wider
  permissions or secrets, and a scan without its own cron; in the framework it runs on the
  templates, filled by the same `scripts/platform/fill.sh`. The generator refuses a pin that is not
  on `origin/main` (with `origin` this repository) or predates platform mode
  (`scripts/test_new_java_project.py`, against a throwaway repository with its own history). CI generates and verifies a platform-mode project (standard
  on Java 25, enterprise on Java 21).
- Platform workflows ([platform-workflows.md](java-spring-boot/docs/platform-workflows.md)):
  `quality.yml`, `security.yml`, `codeql.yml`, `review.yml` and `report.yml` take `project-path` and
  `java-version`, and another repository can call them at a pinned commit. Called that way, the review
  harness, `risk-label.sh` and the report script come from this repository at that commit
  (`job.workflow_sha`), so a pull request there cannot change the gates that judge it; its project
  supplies only its policy, reviews and tests. `review.sh` runs against another project with
  `GUARDRAILS_PROJECT`. This repository's CI calls the same files. The plain `./mvnw verify` moved from
  `java-spring-boot.yml` to `quality.yml`, and the consolidated report from `ci.yml` to `report.yml`.
- Risk tier on the pull request ([review-orchestration.md](java-spring-boot/docs/review-orchestration.md#the-tier-on-the-pull-request);
  `review.sh pr-status`, `tools/review/risk-label.sh`, the `Risk tier` job): a `risk:<tier>` label
  and one comment with the route, the AI reviewers and the reasons, updated on every push. The base
  commit's harness, registry and script classify and label the pull request as data, in the only job
  that can write to it; it never fails the check. Validator rule 13: no other job may write to a pull
  request, permissions must be plain blocks, and the job is pinned by digest.
- AI reviewer recall ([reviewer-recall.md](java-spring-boot/docs/reviewer-recall.md);
  `review.sh recall`): the reviewer that owns each seeded defect reviews the defect's and the fix's
  pull request through the same independent review as CI, with any configured provider. Without
  `--run` it only estimates the tokens; nothing is sent. Not yet run.
- Routing evaluation ([routing-evaluation.md](java-spring-boot/docs/routing-evaluation.md);
  `review.sh route-eval`): every seeded defect opened as a pull request through the risk classifier.
  Baseline: the owning reviewer is required for 15 of 66 defects; of the 19 no gate catches, 3 reach
  their owner and 11 are low with no reviewer. New classifier areas, designed on the tune half only:
  `untrusted_input` (security), `resilience` (reliability), `spring_proxies` (spring); public API
  also requires the security reviewer; concurrency, operations and performance match more. Owning
  reviewer required: tune half 21% to 67%, held-out half 24% to 36%; reviews requested 51 to 76 (of
  528 if every reviewer saw every pull request). Results are recorded in
  [ROUTING.md](java-spring-boot/examples/defects/ROUTING.md), and `RoutingEvaluationTest` fails the
  build when a rule change leaves them stale.
- Agent capacity controller ([capacity-controller.md](java-spring-boot/docs/capacity-controller.md);
  `review.sh capacity`, the `Agent capacity` workflow): review demand rho weighted by risk tier, CI
  queue time and change failure rate set a pressure; the bands (60/75/85/100%) and a recovery window
  below 70% decide the admission for new agent work (`open`, `hold`, `finish-first`, `throttled`,
  `paused`). Agents check it with `tools/review/capacity-status.sh` before starting new noncritical
  work. The article's illustrative day is a test.
- Risk tiers and risk-based routing ([review-orchestration.md](java-spring-boot/docs/review-orchestration.md#risk-tiers)):
  the classifier assigns `very_low`, `low`, `medium`, `high` or `critical`. Only allowlisted files
  (documentation) are very low, an unknown change defaults to low (a human), and a change to a gate is
  critical. New triggers: messaging (Kafka offset and acknowledgement settings, high), irreversible
  data operations and financial calculations (critical). A suggested tier can raise the result but
  never lower it (`review.sh plan --suggest`).
- `Risk policy` job: checks each tier's route (`review.tiers`: approvals of the head commit, a
  maintainer, a design proposal with required sections, auto-merge eligibility) against the pull
  request's reviews, read when the job runs. `review.policy_mode: advisory` (the default here)
  reports and passes; `enforce` blocks.
- Independent AI review in CI (`Independent AI review` job, `review.sh ai-review`,
  [review-orchestration.md](java-spring-boot/docs/review-orchestration.md#independent-ai-review)):
  each reviewer the risk plan requires runs against a model with no tools, and the pipeline binds
  its review to the diff, so the coding agent never relays it. The harness, reviewers, registry and
  policy come from the base commit. Vendor-neutral (`review.independent`): `anthropic`, `openai`
  (and any OpenAI-compatible server), `gemini`, or `command` (any program); provider and model per
  project, per reviewer, or through repository variables. The key is the `AI_REVIEW_API_KEY`
  secret. `mode: advisory` (default) reports; `enforce` blocks; it can block a change, never
  approve one.
- `Consolidated review report` job: one page joining the checks, the tier and its route, the
  independent AI review, the risk policy and review coverage, with the next step (auto-merge, code
  owner review, or domain and architecture review).
- Validator rule 11: the independent review job builds from the base commit, restores no cache and
  has no write permission, and no other job reads its key.

### Changed
- Platform mode records the commit the project files came from in
  `.github/workflows/platform-commit`, and `PlatformCallerTest` requires it to equal the pin, so an
  upgrade that moves only the pins (a Dependabot pull request) fails until the project files follow
  ([platform-workflows.md](java-spring-boot/docs/platform-workflows.md#upgrading-the-pin)).
- The validator's project-path rule treats any condition with a status function as able to run
  after a failed check (`success() == false`, `!(success())`, in any letter case), unless a
  top-level `&&` term requires `success()` or the check. It also refuses an `if:` that puts `${{ }}`
  beside other text, a second `${{ }}` or the final newline of `if: |` and `if: >` (an always-true
  interpolated string), and reads a step's `if:` at the step's own
  key column (`-   uses:` included).
- Every job of the platform workflows that reads `project-path` checks it first (quality, security
  and CodeQL too). The validator requires that check as the job's first step, which cannot be
  skipped, and steps that run after a failure to require that it passed.
- The review harness checks the project's `guardrails.yaml` against its own copy of the registry
  schema and refuses a key it does not know, instead of ignoring it: a project's policy can be newer
  than the harness commit it pins.
- `.github/actions/` (composite actions) is protected like `.github/workflows/` and selects
  `delivery_pipeline` (operations and security), at the repository root too.
- A change to `.github/workflows/` now needs the operations and security reviewers (the
  `delivery_pipeline` area), including the repository root's workflows when the project sits in a
  larger repository: triggers gain `repository_paths`, matched by a file's path from the repository
  root. Before, the root's workflows were critical but required only test-reviewer.
- `review.critical_paths` is now `review.high_risk_paths` (it always meant "at least high").
  Test-only changes are `low` (one human) instead of needing no review.

### Fixed
- `tools/fetch-maven.sh`'s retry from the mirror never helped the caller. The wrapper installs Maven
  in a directory named after a hash of the download URL, so the copy from the mirror landed beside
  the one a plain `./mvnw` looks for, and the caller's next `./mvnw` (review.sh, the CodeQL and SBOM
  builds) downloaded from Maven Central again: on ai-guardrails-lab/order-service#9 Central failed
  both times and Review coverage failed twice. After a try from the mirror succeeds, the script now
  links the plain directory to that copy and runs a plain `./mvnw` once to show it finds it, or
  fails. The tests run the real `mvnw` with a stub `wget`; the earlier ones used a stub `mvnw` that
  could not show where Maven is installed.
- Maven Central rate limits (HTTP 429) no longer fail the build as easily. PMD renders its report
  as a plain file (`outputFormat` xdoc) instead of a site page, so it no longer looks up the parent
  POM's site descriptor, a file Maven Central does not have: a 429 on that lookup failed the
  Quality job twice on the demo project. `.mvn/maven.config` raises Maven's own retries for the
  resolver's retryable statuses, 429 among them, from 3 to 6 on the same repository: 10, 20, 30
  seconds and so on, each wait (including one a Retry-After header asks for) capped at 60 seconds,
  so one request gives up after at most 6 minutes of waiting rather than the default cap's 30. Reproduced and
  verified against a local server that answers every request with 429.
- Enforcing the route: the docs said to set the code-owner ruleset's approval count to 0 under
  enforce. A test showed GitHub then stops requiring code-owner review, so the count stays at 1. The
  merge-queue timeout advice names the real job limits, and the docs say a request for changes
  removing a queued pull request is not verified.
- A project that switched to `policy_mode: enforce`, as review-orchestration.md describes, failed
  three of its own tests: they read the project's `guardrails.yaml` and expected advisory mode. They
  now set the mode they test (found upgrading the demo project to enforce).
- `tools/fetch-maven.sh` downloads its second and third tries from Google's mirror of Maven Central
  (`maven-central.storage-download.googleapis.com`): Maven Central answered every try with HTTP 429
  on #43 and #44. The wrapper still checks the pinned SHA-256. A `MVNW_REPOURL` the caller set is
  kept on every try, and only the Maven download moves, not the build's dependencies.
- The generated README named Java 25 whatever `--java` said.
- Jobs that judge a pull request without a Maven cache (CodeQL, the SBOM scan, review coverage and
  policy, the AI review's harness build) install Maven with `tools/fetch-maven.sh`: up to three
  tries of 60 seconds each, the later ones verbose. One failed download from Maven Central used to
  fail the required gate. Every download is still checked against `distributionSha256Sum` before it
  is installed, and the configuration check requires the script before any uncached `mvnw`.
- Review classifier in a monorepo: a change to the repository's own gates (root
  `.github/workflows/`, rulesets, `CODEOWNERS`, `dependabot.yml`, and `scripts/` in the framework) was
  outside the project's diff and classified low; it is now critical, and those files are part of the
  reviewed diff (`../.github/...`), so a review stops counting when one changes. Any other file
  outside the project keeps the change from being very low and is listed, with its blob ids, in the
  fingerprinted diff. The capacity controller classifies pull requests the same way.
- Review harness: git's warnings are no longer mixed into the diff it parses and fingerprints (a tag
  named like the merge base could otherwise corrupt a file name), and quoted file names (spaces,
  non-ASCII, escapes) are decoded.

## [0.1.0] - 2026-12-02

First tagged release: the Java / Spring Boot stack (instructions, skills, reviewers, quality gates,
CI, review orchestration, project generator, reference order service) and its measurements. Python,
TypeScript and Go are planned. Known limits: the AI layer (instructions, skills, reviewers) is
provided but its effect is not shown. A pilot found no measurable difference on one task (below), and
only Claude Code has hooks.

### Added (measurement)
- Experiment B pilot ([`examples/experiment-b/`](java-spring-boot/examples/experiment-b/RESULTS.md)):
  one feature (order returns) built 3 times each with no guardrails (A), deterministic gates only
  (C) and the full framework (D), by Claude Code with Opus 5.5, scored against hidden checks the
  agent never saw. Every run passed every check (16, and 18 after the suite was tightened); the
  only static finding was one SpotBugs issue in an A run. The full framework cost about 7× as much
  per run and took about 3.5× as long. The task stated every rule explicitly, so this is a ceiling,
  not a verdict. Kits, hidden suite, seeded-variant proof, scorer and raw scores are included.

### Changed (review gate)
- Evidence must hold on the commit: the gate runs every test a reviewer cites as passed evidence
  (in its own Maven project) and requires the named test to run and pass. Before, an existing test
  file was enough, even for a method that does not exist.
- The risk classifier matches removed lines as well as added ones (deleting `@PreAuthorize` or an
  ownership check needs the security reviewer), both names of a renamed file, and treats a large or
  critical-path change as high risk even when no trigger matches. Critical paths now also cover
  nested projects (`reference/order-service`), which the old patterns missed.
- Escalations and set-aside HIGH/CRITICAL findings are approved by a maintainer's pull request
  comment naming the diff fingerprint (`/approve-review sha256:... escalation <reviewer>`), not the
  `review-escalation-approved` label: an approval no longer carries over to later pushes. Only
  someone with admin or maintain permission who is not the pull request author counts, and an
  edited comment never does; the summary names the approver.
- Evidence runs share a 20-minute budget and read reports from a fresh directory; a failed or hung
  run is reported with the rest of the summary, and Maven output is kept as a job artifact.
- The classifier diffs with `--no-renames`, so moving a file out of `src/main` unchanged is still
  classified by its content; diff headers are recognised only outside hunks (a removed `-- ...` SQL
  comment is content) and quoted file names are parsed.
- `.reviews/` is code-owned. Breaking: open pull requests that relied on the label need the comment.
- The Review workflow has two jobs. **Review evidence** runs the cited tests (the pull request's
  code) and uploads only their reports; **Review coverage** builds the gate from source on a fresh
  runner and decides from those reports without running pull request code. `review.sh` refuses
  committed build output under `target/` and rebuilds the gate before each gate run; the gate's
  classpath excludes `target/classes`, and reports are parsed with the JDK's own XML parser. The
  classifier diffs with `--text`, so `.gitattributes` cannot hide a file's content. The
  configuration validator requires the two-job split, forbids a cache in the gate's job (jobs that
  run pull request code can write the Maven cache), and rejects committed `target/` output.
- Security (SBOM and Trivy) and CodeQL no longer restore the Maven cache: jobs that run pull request
  code can save it, and a poisoned CycloneDX plugin could drop a vulnerable dependency from the SBOM.
  The validator rejects a cache in any job whose verdict judges the pull request.

### Fixed
- `deadlock-lock-order`: `TransfersTest` forces the interleaving instead of relying on 200,000
  racing transfers, so it detects the defect on every run (it sometimes missed it in CI).
- Order service: an idempotency key belongs to one customer. Another customer of the same tenant
  who sent the same key and body used to receive the first customer's order; now it is a new
  order (`V3` migration: key unique per tenant, customer and key; existing keys take their order's
  customer). Replay also checks ownership. **Deploy:** stop every instance of the previous version
  before V3 runs (no rolling deploy, no application-only rollback after V3; fix forward). The
  previous version replays keys across customers, so it must not run against the new schema.
  Tests: another customer's key, another tenant's key, a key row pointing at another customer's
  order, and the migration on a populated database.
- Order service: of two simultaneous requests with the same key, the one that loses gets 409 (retry
  to replay the order) instead of 500. The key is inserted before commit, so the conflict is seen
  inside the request. The test holds the product row lock so both requests always overlap.
- Order service: a cancelled order could still be read as `PLACED` right after the cancel
  returned. Spring Data Redis evicts asynchronously by default, so the eviction could land after
  the next read; the cache writer now writes immediately. This made
  `OrderApiTest.cancellingReleasesStockAndIsVisibleImmediately` fail intermittently under load.
  `OrderCacheTest` pauses Redis during a cancel to prove the eviction is synchronous, every run.
  Cancel, and a redelivered payment message, now evict even when nothing changed, so a retry after
  a failed eviction clears the stale entry. Redis calls time out (2 s, connect 1 s). While Redis is
  down, reads and cache puts fall back to the database (counted in `orders.cache.errors`), and after
  a failure cached reads skip Redis for `orders.cache.bypass-for` (30 s), so an outage costs one
  timeout per window instead of two per read. A failed eviction still fails the request, after the
  change committed, and the retry is safe. The cache advice wraps the transaction advice
  explicitly, so this does not depend on bean order.
- Order service: a payment never waits for Redis. After commit, the consumer only records the
  order's key in a bounded, de-duplicated set of pending evictions; one dedicated thread evicts
  them, and while Redis is down probes once per back-off interval (1 s doubling to 30 s), not once
  per key. A key is dropped when the set is full or its entry would have expired anyway (metrics
  `orders.cache.evictions.pending`, `orders.cache.eviction.failures`,
  `orders.cache.evictions.dropped`). Payments keep being recorded at full speed during an outage,
  and nothing shares the outbox scheduler.
- Order service: a payment message that can never succeed (unreadable JSON, a missing field) goes
  to `payments.events.DLT` at once; an unreachable database (no connection, or a connection lost in
  a failover) is retried with back-off for up to five minutes, while a conflict such as a deadlock
  gets the quick retries; anything else gets a few quick retries, then the DLT. Dead-lettering is counted after
  the publish succeeds (`orders.messages.dead.lettered`; failures in
  `orders.messages.dead.letter.failures`). Replaying is safe: the consumer is idempotent by message
  id.
- Order service: requests with the same idempotency key are serialized by an advisory lock, so a
  retry racing the original replays its order instead of failing as out of stock. A request that
  waits more than 2 s for its key gets 409 key-in-use (`Retry-After`) instead of holding a
  connection.
- Order service: the two 409s of `POST /orders` have distinct problem types; "key in use" carries
  `Retry-After`.
- Order service: stock rows are locked in SKU order when placing, cancelling and importing, so two
  writers for the same products in opposite order no longer deadlock (a 500).
  `OutboxPublisherTest` no longer assumes fewer than 100 pending events.
- `TaskExecutionConfigTest.shutdownCompletesRunningAndQueuedWork` no longer depends on timing: its
  tasks finish only once shutdown has begun, so a graceful shutdown completes them and `shutdownNow`
  drops them, on any machine. It sometimes missed the `shutdown-drops-async-work` defect.
- Review gate: a `CHANGES_REQUIRED` decision blocks, even with no findings; a review whose
  `reviewer` is not the reviewer it is filed under blocks; a HIGH or CRITICAL finding marked
  `not-applicable` blocks until a maintainer accepts the risk (an `/approve-review` comment; see
  "Changed (review gate)").

### Changed
- CI: the order-service seeded-defect job runs as two parallel shards
  (`detect_defects.py --shard K/N`, whole cases per shard; only shard 1 runs the clean baseline).
  One job took 58.6 of its 60 minutes after #18.
- One required check: `ci.yml` calls every guardrail workflow (now reusable) and ends with the
  **Engineering Guardrails Gate**, which runs `if: always()` and passes only if every workflow
  succeeded; rulesets require only the gate. Scheduled scans keep their own schedules.
- The benchmark smoke run and the Java 21/25 compatibility matrix are now required (through the
  gate): a configuration that stops passing is no longer "Tested".
- Each push to `main` has its own concurrency group, so no commit on `main` loses its run.
- Root CODEOWNERS owns build files, gate configuration, agent instructions, registries and schemas in
  any stack (`**/` patterns), including build wrappers and dependency manifests for Gradle, npm,
  Python and Go.
- Policy: how to change required checks without stranding pull requests (update the ruleset with
  PUT, in order), and how to roll back.

### Added
- `validate-configurations.py`: the gate must need every other job of its workflow, run with
  `if: always()`, and its jq filter must fail closed against fixtures (failed, cancelled, skipped, no
  jobs); only `ci.yml` may run on push or pull requests and every reusable workflow must be called
  from it (`.yml` and `.yaml`; an `on:` that is not a block mapping is rejected); the gate step cannot
  be neutralised (one step, no `continue-on-error`, `RESULTS` from `toJSON(needs)`, nothing after the
  filter); required checks cannot name a reusable caller job; no workflow reads labels from the
  event payload; every path the Java registry protects must be owned in the root CODEOWNERS
  (whole-segment matching, last match wins). The validator has its own tests, run in CI, and each
  check has a test that it fails on its fault.
- Landing page: live CI badges, key measured figures, quick start, prerequisites (JDK, Git, Perl, jq, Python 3, Docker).
- `AssistantCompatibilityTest`: agent and skill metadata each assistant needs for discovery (names match files, descriptions present, reviewers read-only in every format) and hook commands that exist.
- Repository files: MIT `LICENSE`, `CONTRIBUTING.md`, `SECURITY.md`, this changelog.
- Shared schemas in `shared-engineering-policies/schemas/`: `guardrails.schema.json` (stack registry)
  and `review-result.schema.json` (reviewer output); the Java template's copies must match.
- `scripts/validate-configurations.py`: repository-wide consistency checks (required checks name real
  CI jobs, actions pinned to SHAs, workflow permissions) in CI as `Configuration consistency`.

## Before 0.1.0 (untagged, 2026-11-28)

### Added
- Adoption profiles (`--profile essential|standard|enterprise`), tested Java 21 and 25 with Spring
  Boot 4.2, mutation testing (PIT) in the enterprise profile, baseline mode for existing codebases (#14).
- 66 paired seeded cases and 6 clean controls; findings classified as target, valid-unrelated,
  confirmed false positive, unverified or false negative (#13).
- Risk-based review orchestration: diff classifier, common reviewer schema, reviews bound to the exact
  diff, `Review coverage` gate (#12).
- Canonical guardrail registry `guardrails.yaml` with a drift check (#11).
- AI-agent security controls (sandbox, network allowlist, command and MCP policy, audit log) and a
  policy for unfixed vulnerabilities; Trivy reports every HIGH/CRITICAL (#10).
- Performance validation framework with JMH benchmarks and measured results (#9).
- Reference order service with Spring Boot guardrails; static-analysis exclusion registry (#7).
- Candidate-rule evaluation; ten rules promoted on evidence (#6).
- Rulesets for `main`, explicit harness execution statuses, broader protected paths (#5).
- Status table of operational and planned controls (#4); project generator (#3); README (#2).
- Monorepo with measured Java and Spring Boot guardrails (#1).

### Fixed
- Order timestamps stored at database precision, so idempotent replays match on Linux (#8).
