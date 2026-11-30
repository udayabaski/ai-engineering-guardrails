# Changelog

Notable changes, newest first. The format follows [Keep a Changelog](https://keepachangelog.com/);
the project has no tagged release yet.

## Unreleased

### Fixed
- Order service: an idempotency key belongs to one customer. Another customer of the same tenant
  who sent the same key and body used to receive the first customer's order; now it is a new
  order (`V3` migration: key unique per tenant, customer and key; existing keys take their order's
  customer). Replay also checks ownership. V3 is the expand step of an expand/contract change:
  `customer_id` stays nullable so the previous version keeps working during a rolling deploy; a
  later release sets it `NOT NULL`. Tests: another customer's key, another tenant's key, the
  migration on a populated database, and an insert by the previous version after V3.
- Order service: of two simultaneous requests with the same key, the one that loses gets 409 (retry
  to replay the order) instead of 500. The key is inserted before commit, so the conflict is seen
  inside the request. The test holds the product row lock so both requests always overlap.
- Order service: a cancelled order could still be read as `PLACED` right after the cancel
  returned. Spring Data Redis evicts asynchronously by default, so the eviction could land after
  the next read; the cache writer now writes immediately. This made
  `OrderApiTest.cancellingReleasesStockAndIsVisibleImmediately` fail intermittently under load.
  `OrderCacheTest` pauses Redis during a cancel to prove the eviction is synchronous, every run.
  Cancel now evicts even an already-cancelled order, so retrying after a failed eviction clears the
  stale entry, and Redis calls time out after 2 s.
  `OutboxPublisherTest` no longer assumes fewer than 100 pending events.
- Review gate: a `CHANGES_REQUIRED` decision blocks, even with no findings; a review whose
  `reviewer` is not the reviewer it is filed under blocks; a HIGH or CRITICAL finding marked
  `not-applicable` blocks until a maintainer accepts the risk (`review-escalation-approved`).

### Changed
- One required check: `ci.yml` calls every guardrail workflow (now reusable) and ends with the
  **Engineering Guardrails Gate**, which runs `if: always()` and passes only if every workflow
  succeeded; rulesets require only the gate. Scheduled scans keep their own schedules.
- The benchmark smoke run and the Java 21/25 compatibility matrix are now required (through the
  gate): a configuration that stops passing is no longer "Tested".
- The Review job reads the `review-escalation-approved` label through the API when it runs (a
  re-run reuses the event payload, so labels taken from the event were stale): approving an
  escalation is now "add the label, re-run the failed Review job". Each push to `main` has its own
  concurrency group, so no commit on `main` loses its run.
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

## 2026-11-28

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
