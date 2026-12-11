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
| Compile-time bug patterns | Error Prone: ERROR-level checks, plus `BigDecimalEquals`, `MissingCasesInEnumSwitch`, `ModifyCollectionInEnhancedForLoop` and `StreamResourceLeak` raised to ERROR | `compile` | SpotBugs may report similar bugs; other WARNING-level checks are advisory |
| Null safety | NullAway, JSpecify mode, `@NullMarked` packages | `compile` | SpotBugs `NP_*` detectors are advisory |
| Naming, complexity, lost exception causes, eager logging, smells | PMD (`config/pmd/ruleset.xml`, 9 rules) | `verify` | None |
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
- **CI:** `ci.yml` calls the reusable workflows `quality.yml` (the default gate), `security.yml` (Gitleaks and Trivy; also daily on its own), `codeql.yml` (also weekly) and `review.yml` (enterprise), then the **Engineering Guardrails Gate**; Dependabot proposes updates.
- **Opt-in, not configured yet (add a Maven profile when adopted):** PIT mutation testing, OpenRewrite (`rewrite:dryRun`), OWASP Dependency-Check (needs an NVD API key; use it only if it replaces Trivy as the vulnerability owner).
- **Add when the project needs it:** Testcontainers (first database or broker), JMH (first measured hot path; levels and run rules in [performance.md](performance.md)), Gatling or k6 (first deployed service), Trivy image scan (first container image), OpenTelemetry (first collector), JFR (built into the JDK: `-XX:StartFlightRecording`).
- **Not used:** Checkstyle (overlaps Spotless and PMD). SonarQube is optional for organizations that already run it as a dashboard; it must not become a second gate.

## Review orchestration
The reviewers a change needs are decided by a deterministic classifier over its diff (`guardrails.yaml`, `review.triggers`), not by the coding agent's judgment alone. Each review uses the common schema (`review-result.schema.json`) and is bound to the exact diff; the required `Review coverage` check fails on missing, stale or incomplete reviews, unverified HIGH/CRITICAL findings, evidence that does not exist, and unresolved escalations ([review-orchestration.md](review-orchestration.md)).

## Guardrail registry
[`guardrails.yaml`](../guardrails.yaml) is the canonical statement of this stack's standard: the stack, the quality floor, the protected paths and where each is enforced, the agents and skills that exist once per assistant, the reviewers each risk area needs, and every policy with the tools, tests and reviewers that enforce it and the seeded cases that prove it. Version 1 does not generate configuration. `GuardrailsRegistryTest` fails the build on drift: an agent or skill that differs between assistants, a protected path missing from the hook, the shell guard or CODEOWNERS, a coverage floor or SpotBugs setting that differs from `pom.xml`, or a policy naming a rule that is not configured, is excluded, or did not catch its seeded case. Change the registry and the configuration in the same pull request.

## Vulnerability policy
Trivy scans the SBOM on every pull request, on `main` and daily. Every HIGH and CRITICAL finding, fixed or not, is reported in the job summary and in code scanning.

| Finding | Decision | Deadline |
|---|---|---|
| HIGH or CRITICAL with a fix | Blocks the merge until the dependency is updated | Before merge |
| CRITICAL without a fix | Mitigate (remove or isolate the code path, configuration, WAF rule), or accept the risk with an entry in `.trivyignore.yaml`, or block the release | Decision within 7 days |
| HIGH without a fix | Same choices | Decision within 30 days |
| Known exploited (CISA KEV) or reachable from an endpoint without a mitigation | Blocks the release | Immediately |

A risk acceptance in `.trivyignore.yaml` needs the vulnerability id, a statement (why the risk is acceptable or how it is mitigated, owner, ticket) and an `expired_at` no more than 90 days ahead; it needs code-owner approval. Trivy stops honoring an expired entry, so the decision resurfaces. Never lower the scanned severity or add `--ignore-unfixed` to the report.

## AI agent security
The development environment is a separate security boundary from the application. Its controls (sandbox, network allowlist, command policy, MCP policy, secret isolation, read-only reviewers, dependency approval, audit trail, budgets, approval boundaries) are described with their strength and limits in [agent-security.md](agent-security.md); `AgentSecurityPolicyTest` keeps the configuration from being weakened.

## Exclusions and suppressions
Every exclusion and suppression is listed in [`static-analysis-exclusions.md`](static-analysis-exclusions.md) with its rule, scope, justification, regression tests and approval. Only a human approves one; the same applies to suppression annotations and comments and to any static-analysis configuration change. SpotBugs stays at threshold Low. `SuppressionRegistryTest` fails the build on an unregistered source suppression.

## Adding a static-analysis rule
Do not turn on rule sets wholesale. A rule enters the gate only with measured evidence:

1. Add a seeded case for the defect it should catch: the defect variant, its fix, and a test if behavior is affected.
2. Add the rule to `examples/rule-candidates/pmd-candidates.xml` (PMD), or rely on Error Prone's WARNING-level checks, which are always evaluated.
3. Run `python3 -I scripts/detect_defects.py --jobs 4 --candidates --write` and read `examples/rule-candidates/CANDIDATES.md`.
4. Promote only a rule with the verdict **promote**: it catches a seeded defect no current gate catches, with no false positive on any corrected variant and no noise on the clean application. A clean rule that only repeats an existing gate is *redundant* and stays out (one gating owner per concern).
5. Promote it in `config/pmd/ruleset.xml` or as `-Xep:<Check>:ERROR` in `pom.xml`, naming the case that justifies it, and record the new expectations in the case.

The first evaluation ran PMD's quickstart set (about 200 rules) plus 20 targeted rules, and every Error Prone warning, against 36 cases. Eleven rules qualified and ten were promoted; PMD's `NonExhaustiveSwitch` stays out because Error Prone's `MissingCasesInEnumSwitch` owns the same defect at compile time. Most of the rest never fired, and the style rules fired on almost every correct file: `MethodArgumentCouldBeFinal` reported 32 of 36 corrected variants.

## Merge policy
The rulesets require one check, the **Engineering Guardrails Gate** (`ci.yml`). It runs after every guardrail workflow with `if: always()` and passes only if each one succeeded: a failed, cancelled or unexpectedly skipped workflow blocks the merge. A new guardrail is added to `ci.yml` and the gate's `needs`, not to the rulesets; prevent agents from self-approving policy changes. Coverage minimums live in `pom.xml` and may only rise (the review gate compares the quality floors in `guardrails.yaml` with the merge base and blocks a lower one unless a maintainer approves it); set performance thresholds after establishing a baseline. Fail closed on missing required evidence.

## Protecting the gates
Agents must not change the definition of success to achieve success. Gate configuration is protected at three levels, from weakest to strongest:

| Level | Mechanism | What it does | Limitation |
|---|---|---|---|
| Agent session | `.claude/hooks/protect-gates.sh` (PreToolUse) | Edits to gate, reviewer, skill and instruction files become a permission prompt with a reason | Guardrail only: shell commands can still write files; other clients need their own equivalent |
| Repository | `.github/CODEOWNERS` | Changes to gate files need code-owner review | Effective only with the branch-protection setting below |
| Branch | Rulesets on `main` (`.github/rulesets/`) | Required checks, pull requests, code-owner review with stale approvals dismissed; no direct pushes, force pushes or deletion | A repository setting: apply it once per repository (below) |

Apply the two rulesets in `.github/rulesets/` once per repository (GitHub CLI, admin rights):

```sh
for f in .github/rulesets/*.json; do gh api -X POST "repos/OWNER/REPO/rulesets" --input "$f"; done   # first time only
```

POST creates a ruleset. When a ruleset already exists, update it in place instead; a second POST
adds another ruleset whose requirements stack on the first. List rulesets with
`gh api repos/OWNER/REPO/rulesets`, then update one with
`gh api -X PUT repos/OWNER/REPO/rulesets/ID --input FILE`.

**Changing the required checks** (for example, moving from per-job checks to the gate): a pull request
can only report the checks its own workflows define. So merge the last pull request that still
reports the old checks, switch the ruleset with PUT, then merge the pull request that introduces the
new checks, and re-run CI on open pull requests (bring them up to date with `main` first). To roll
back, mirror it: PUT the previous required checks first, then merge the revert (it reports the old
checks), then bring open pull requests up to date. In the other order the revert can never report
the gate it removes, and the ruleset allows no bypass.

- `main-required-checks.json`: every change goes through a pull request; the Engineering Guardrails Gate must pass on an up-to-date branch; no force push or deletion. Nobody can bypass it, admins included.
- `main-code-owner-review.json`: one code-owner approval, dismissed when new commits are pushed. Repository admins may bypass it, through a pull request only, because a sole maintainer cannot approve their own pull request. Remove the bypass once a second code owner exists.

The required check name must match the gate job's name; `scripts/validate-configurations.py` (in the framework repository) checks it, and that the gate needs every other job.

Protected paths (hook prompt and CODEOWNERS): `pom.xml`, `.mvn/`, `mvnw*`, `config/`, `.github/workflows/`, `.github/actions/`, `.github/dependabot.yml`, `.github/CODEOWNERS`, `.gitleaksignore`, `.trivyignore`, `AGENTS.md`, `CLAUDE.md`, `docs/policy.md`, `.claude/settings.json`, `.claude/hooks/`, `ArchitectureTest` and the reviewer, skill and instruction definitions (`docs/reviewers/`, `.claude/agents/`, `.claude/skills/`, `.codex/`, `.agents/`, `.github/agents/`, `.github/skills/`, `.github/copilot-instructions.md`), plus `scripts/` and `examples/` (seeded defects and candidate rules). CODEOWNERS also covers all of `src/test/`: a weakened test is a weakened gate, but ordinary test edits should not interrupt the agent with a prompt. Keep the hook and CODEOWNERS lists in sync.

## Feedback loop
| Gate | When | Checks |
|---|---|---|
| Post-edit hook | After an agent edits a Java file | Spotless formats the file (`.claude/hooks/format-java.sh`) |
| Local verify | Before commit or push | `./mvnw -B clean verify` |
| Pull request | CI | `ci.yml`: every guardrail workflow, then the Engineering Guardrails Gate |
| Nightly | Scheduled | Trivy against new CVEs (`security.yml`); add PIT here when adopted |

A finding exception (SpotBugs exclude filter, `.trivyignore`, `.gitleaksignore`, PMD/Error Prone suppression, lowered threshold) needs a tracked owner, reason, compensating control, expiry and human approval, recorded next to the exclusion. Never silently suppress findings.

## Risk routing
All changes: fast checks. Security, public API, persistence, async, dependency or deployment changes: relevant specialist review plus targeted tests. Hot-path changes: repeatable JMH or service load tests. Reviewers must distinguish confirmed defects from hypotheses and state unverified areas. Human approval is required for high-risk changes.
