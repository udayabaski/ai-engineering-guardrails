# Engineering policy
This starter separates enforceable checks from contextual review. It does not certify production readiness.

| Area | Required evidence | Contextual review |
|---|---|---|
| Formatting | Spotless | None unless project conventions differ |
| Correctness | Error Prone, NullAway, PMD, SpotBugs, unit tests | Nullability at boundaries, error semantics, API compatibility |
| Security | FindSecBugs, CodeQL, Gitleaks, Trivy, authorization tests | Tenant isolation, auth flows, data exposure, abuse cases |
| Architecture | ArchUnit | Domain boundaries, dependency direction, cohesion |
| Performance | Relevant benchmark or query-count evidence for changed hot paths | Boxing, allocations, N+1, pagination, pool sizing |
| Reliability | Failure and concurrency tests for risky paths | Transactions, retries, idempotency, bounded queues, deadlines |
| Testing | JUnit, JaCoCo gate | Negative cases, Testcontainers for real DB behavior, contract tests |
| Operations | Actuator exposure test, configuration review, smoke test | Metrics, traces, safe logs, probes, graceful shutdown |
| Supply chain | Maven Enforcer, CycloneDX SBOM, Trivy, Dependabot, pinned actions and wrapper checksum | Dependency provenance, license and version support |

## Tool ownership
Each rule has exactly one gating owner. Other tools may report the same issue, but a finding is fixed or accepted in the owner's terms. Do not add a tool that gates a concern already owned here; change the owner deliberately instead.

| Concern | Owner (gates) | Where it runs | Overlap that does not gate |
|---|---|---|---|
| Layout and formatting | Spotless + Google Java Format | `verify` | None. Checkstyle is intentionally not used. |
| Java, Maven and plugin versions; dependency convergence | Maven Enforcer | `validate` | None |
| Compile-time bug patterns | Error Prone (ERROR-level checks) | `compile` | SpotBugs may report similar bugs |
| Null safety | NullAway, JSpecify mode, `@NullMarked` packages | `compile` | SpotBugs `NP_*` detectors are advisory |
| Naming, smells and inefficient source patterns | PMD (`config/pmd/ruleset.xml`) | `verify` | None |
| Bytecode-level bugs | SpotBugs | `verify` | None |
| Security bug patterns | FindSecBugs | `verify` | CodeQL may report the same sink |
| Security data flow and taint | CodeQL `security-extended` | `codeql.yml` | FindSecBugs |
| Hardcoded secrets | Gitleaks (full history) and GitHub push protection | `security.yml` | Trivy secret scanning is not enabled |
| Dependency inventory | CycloneDX | `generate-resources` | None |
| Vulnerable dependencies | Trivy on the CycloneDX SBOM (HIGH/CRITICAL with a fix) | `security.yml`, daily | Dependabot alerts are informational |
| Dependency updates | Dependabot (Maven and GitHub Actions) | GitHub | None. Use Renovate instead only off GitHub. |
| Architectural boundaries | ArchUnit (`ArchitectureTest`) | `test` | None |
| Behavior | JUnit 5, Mockito, Spring test | `test` | None |
| Coverage floor | JaCoCo `check` (line and branch) | `verify` | None |
| Operational exposure | Actuator, guarded by `ActuatorExposureTest` | `test` | None |

## Adoption tiers
- **Default gate (`./mvnw -B clean verify`, every change):** Enforcer, Error Prone, NullAway, tests, ArchUnit, Spotless, PMD, SpotBugs with FindSecBugs, the JaCoCo gate and the CycloneDX SBOM.
- **CI jobs:** `quality.yml` (the default gate), `security.yml` (Gitleaks and Trivy, also daily), `codeql.yml` and Dependabot.
- **Opt-in, not configured yet (add a Maven profile when adopted):** PIT mutation testing, OpenRewrite (`rewrite:dryRun`), OWASP Dependency-Check (needs an NVD API key; use it only if it replaces Trivy as the vulnerability owner).
- **Add when the project needs it:** Testcontainers (first database or broker), JMH (first measured hot path), Gatling or k6 (first deployed service), Trivy image scan (first container image), OpenTelemetry (first collector), JFR (built into the JDK: `-XX:StartFlightRecording`).
- **Not used:** Checkstyle (overlaps Spotless and PMD). SonarQube is optional for organizations that already run it as a dashboard; it must not become a second gate.

## Merge policy
All checks in `quality.yml`, `security.yml` and `codeql.yml` are required in branch protection; prevent agents from self-approving policy changes. Coverage minimums live in `pom.xml` and may only rise; set performance thresholds after establishing a baseline. Fail closed on missing required evidence.

## Protecting the gates
Agents must not change the definition of success to achieve success. Gate configuration is protected at three levels, from weakest to strongest:

| Level | Mechanism | What it does | Limitation |
|---|---|---|---|
| Agent session | `.claude/hooks/protect-gates.sh` (PreToolUse) | Edits to gate, reviewer, skill and instruction files become a permission prompt with a reason | Guardrail only: shell commands can still write files; other clients need their own equivalent |
| Repository | `.github/CODEOWNERS` | Changes to gate files need code-owner review | Effective only with the branch-protection setting below |
| Branch | Rulesets on `main` (`.github/rulesets/`) | Required checks, pull requests, code-owner review with stale approvals dismissed; no direct pushes, force pushes or deletion | A repository setting: apply it once per repository (below) |

Apply the two rulesets in `.github/rulesets/` once per repository (GitHub CLI, admin rights):

```sh
for f in .github/rulesets/*.json; do gh api -X POST "repos/OWNER/REPO/rulesets" --input "$f"; done
```

- `main-required-checks.json`: every change goes through a pull request; the CI checks must pass on an up-to-date branch; no force push or deletion. Nobody can bypass it, admins included.
- `main-code-owner-review.json`: one code-owner approval, dismissed when new commits are pushed. Repository admins may bypass it, through a pull request only, because a sole maintainer cannot approve their own pull request. Remove the bypass once a second code owner exists.

The required check names must match the CI job names; a renamed job leaves the ruleset waiting for a check that never reports.

Protected paths (hook prompt and CODEOWNERS): `pom.xml`, `.mvn/`, `mvnw*`, `config/`, `.github/workflows/`, `.github/dependabot.yml`, `.github/CODEOWNERS`, `.gitleaksignore`, `.trivyignore`, `AGENTS.md`, `CLAUDE.md`, `docs/policy.md`, `.claude/settings.json`, `.claude/hooks/`, `ArchitectureTest` and the reviewer, skill and instruction definitions (`docs/reviewers/`, `.claude/agents/`, `.claude/skills/`, `.codex/`, `.agents/`, `.github/agents/`, `.github/skills/`, `.github/copilot-instructions.md`), plus `scripts/` and `examples/defects/`. CODEOWNERS also covers all of `src/test/`: a weakened test is a weakened gate, but ordinary test edits should not interrupt the agent with a prompt. Keep the hook and CODEOWNERS lists in sync.

## Feedback loop
| Gate | When | Checks |
|---|---|---|
| Post-edit hook | After an agent edits a Java file | Spotless formats the file (`.claude/hooks/format-java.sh`) |
| Local verify | Before commit or push | `./mvnw -B clean verify` |
| Pull request | CI | `quality.yml`, `security.yml`, `codeql.yml` |
| Nightly | Scheduled | Trivy against new CVEs (`security.yml`); add PIT here when adopted |

A finding exception (SpotBugs exclude filter, `.trivyignore`, `.gitleaksignore`, PMD/Error Prone suppression, lowered threshold) needs a tracked owner, reason, compensating control, expiry and human approval, recorded next to the exclusion. Never silently suppress findings.

## Risk routing
All changes: fast checks. Security, public API, persistence, async, dependency or deployment changes: relevant specialist review plus targeted tests. Hot-path changes: repeatable JMH or service load tests. Reviewers must distinguish confirmed defects from hypotheses and state unverified areas. Human approval is required for high-risk changes.
