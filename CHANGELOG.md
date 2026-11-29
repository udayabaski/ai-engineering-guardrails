# Changelog

Notable changes, newest first. The format follows [Keep a Changelog](https://keepachangelog.com/);
the project has no tagged release yet.

## Unreleased

### Added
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
