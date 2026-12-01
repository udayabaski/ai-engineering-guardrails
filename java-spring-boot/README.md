# Spring Boot AI Guardrails (starter)
Part of [ai-engineering-guardrails](../README.md): the reference stack, measured against the [shared layer model](../shared-engineering-policies/layer-model.md).

A Java 25 / Spring Boot 4.2 / Maven reference (Java 21 also tested; see [docs/adoption.md](docs/adoption.md)) for evidence-based AI-assisted engineering. It applies the same checks to human and AI code. This is a starter, not a production-ready certification.

## Quick start
Install JDK 25. Maven is not required: `./mvnw` (or `mvnw.cmd` on Windows) downloads the pinned, checksum-verified Maven 3.9.16 on first use. (To target Java 21 instead, change `java.version` in `pom.xml` and `java-version` in the three workflows.) From this directory:
```sh
./mvnw spotless:apply
./mvnw -B clean verify
```
The first command formats files. The second runs Maven Enforcer, Error Prone and NullAway at compile time, unit/HTTP/architecture tests, Spotless, PMD, SpotBugs with FindSecBugs and the JaCoCo coverage gate, and writes a CycloneDX SBOM to `target/classes/META-INF/sbom/`. Inspect output under `target/`. The sample is a tiny public price-calculation endpoint (`GET /subtotal`) showing a validated, bounded request record, RFC 9457 problem-detail 400 responses, HTTP-level negative tests and a health-only Actuator surface with liveness/readiness probes. It is not a production application or security implementation: it intentionally omits persistence and authentication; do not deploy as-is. Plugin compatibility was checked with JDK 25.0.4 and Maven 3.9.16 on 2026-11-27.

## AI integrations
- Claude Code: `CLAUDE.md`, `.claude/agents/`, `.claude/skills/`, and hooks in `.claude/settings.json`: edits to quality-gate files need human approval, and edited Java files are formatted with Spotless.
- Codex: `AGENTS.md`, `.codex/agents/`, `.agents/skills/`.
- Copilot: `.github/copilot-instructions.md`, `.github/agents/`, `.github/skills/`.
Adapters are example definitions and must be tested with your installed client; tool names, discovery and orchestration vary. Read-only reviewer intent is not a security boundary; configure runtime permissions. All three skill copies contain the same instructions. Update them together.

## Adopt in an existing project
Use baseline mode: `tools/baseline/create.sh` records today's SpotBugs and PMD findings and coverage as tracked debt, so the gate fails only on new findings; `--prune` removes fixed debt and `BaselineDebtTest` keeps it from growing. Profiles (essential, standard, enterprise), the tested Java and Spring Boot versions, and the manual steps are in [docs/adoption.md](docs/adoption.md). Workflows pin actions to full commit SHAs and verify tool downloads by checksum; Dependabot proposes updates. Choose a license before a public release.

## Architecture
> Use AI for engineering judgment. Use deterministic tools for enforcement. Use tests and measurements for evidence.

| Layer | What it is here | Authority |
|---|---|---|
| 1. Engineering instructions | `AGENTS.md`, `CLAUDE.md`, `.github/copilot-instructions.md`, `docs/policy.md` | Guidance the agent reads; not enforcement |
| 2. Skills | `implement-feature`, `quality-gate`, `security-audit`, `performance-audit`, `database-change`, `production-readiness` | Repeatable procedures |
| 3. Specialist reviewers | security, performance, spring, architecture, reliability (incl. concurrency), test, operations, dependency | Advisory, read-only; findings need evidence or a test |
| 4. Deterministic gates | `./mvnw -B clean verify` plus CI scans (see the table below) | Blocking |
| 5. CI/CD enforcement | GitHub Actions, branch protection, human approval | Blocking |

Order matters: the coding agent runs the cheap deterministic gates first and fixes failures, then risk-relevant reviewers look only at code that already passes. A failure at any layer returns to the coding agent. Reviewers never relax a gate, and an AI review that is missing, malformed or incomplete is not a pass.

## Toolset reference
Status: **Gate** fails `./mvnw verify` · **CI gate** fails a GitHub workflow · **Included** present but not blocking · **Planned** add when the project needs it (see adoption tiers in `docs/policy.md`) · **Not used** deliberately left out. Each concern has exactly one gating owner (ownership table in `docs/policy.md`).

| Tool | Purpose | Priority | Status in this repo | Where / how |
|---|---|---|---|---|
| Spotless | Automatic code formatting | Essential | Gate | `spotless:check` in `verify`; `./mvnw spotless:apply` to fix |
| Google Java Format | Consistent Java formatting | Essential | Gate | Formatter used by Spotless |
| Checkstyle | Naming and conventions beyond formatting | Recommended | Not used | Overlaps Spotless (layout) and PMD (naming); add PMD naming rules instead |
| SpotBugs | Bytecode-level bug detection | Essential | Gate | `spotbugs:check`, effort Max, threshold Low |
| PMD | Source-level analysis, inefficient patterns | Essential | Gate | `config/pmd/ruleset.xml` (focused baseline; expand after triage) |
| FindSecBugs | Java security vulnerability patterns | Essential | Gate | SpotBugs plugin; one documented exclusion in `config/spotbugs/exclude.xml` |
| Maven Enforcer | Java, Maven and dependency constraints | Essential | Gate | Java ≥ 25, Maven ≥ 3.9, pinned plugins, no dynamic versions, dependency convergence |
| OWASP Dependency-Check | Vulnerable dependencies | Essential (SCA) | Not used | SCA is owned by Trivy (no NVD API key needed); use Dependency-Check only as a replacement owner |
| Gitleaks | Hardcoded secrets | Essential | CI gate | `security.yml`, full git history; also enable GitHub push protection |
| ArchUnit | Architectural boundaries | Essential | Gate | `ArchitectureTest`: layers, package placement, no field injection, no generic exceptions, no `System.out` or JUL |
| JUnit 5 | Unit testing | Essential | Gate | Unit, HTTP (`MockMvcTester`) and Actuator exposure tests |
| Mockito | Mock-based testing | Recommended | Included | From `spring-boot-starter-test`; agent attached explicitly for JDK 21+ |
| JaCoCo | Code coverage | Essential | Gate | Minimum 80% line, 70% branch (`coverage.*.minimum` in `pom.xml`; may only rise) |
| Testcontainers | Real database and infrastructure tests | Recommended | Planned | With the first database, cache or broker (Spring Boot `@ServiceConnection`) |
| Error Prone | Compile-time bug detection | Recommended | Gate | `maven-compiler-plugin`; needs `.mvn/jvm.config` |
| NullAway / JSpecify | Null-safety enforcement and annotations | Recommended | Gate | JSpecify mode, `@NullMarked` packages |
| PIT | Mutation testing | Advanced | Planned | Opt-in profile and nightly job; starting target 70% mutation score |
| CodeQL | Deeper static security analysis | Recommended | CI gate | `codeql.yml`, `security-extended` queries |
| JMH | JVM microbenchmarking | Recommended | Planned | `benchmarks/` module with the first measured hot path |
| JFR | JVM profiling | Recommended | Included | Built into the JDK: `-XX:StartFlightRecording=duration=60s,filename=app.jfr` |
| Gatling / k6 | Load and performance testing | Recommended | Planned | Pre-release job against a deployed service |
| OpenRewrite | Automated Java and Spring modernization | Advanced | Planned | Manual `rewrite:dryRun`; never bound to the build |
| SonarQube | Centralized quality reporting | Optional | Not used | Dashboard only if your organization runs it; must not become a second gate |
| CycloneDX | Software bill of materials | Recommended | Gate | Configured by the Boot parent; `META-INF/sbom/application.cdx.json` |
| Trivy | Vulnerability, container and config scanning | Recommended | CI gate | `security.yml`: scans the SBOM (HIGH/CRITICAL with a fix), daily. Image scan planned with the first Dockerfile |
| Dependabot / Renovate | Dependency updates | Recommended | Included | `.github/dependabot.yml` (Maven and Actions, weekly). Renovate only if not on GitHub |
| Spring Boot Actuator | Operational health and metrics | Recommended | Included | Health and probes only; `ActuatorExposureTest` guards the exposure |
| Micrometer / OpenTelemetry | Observability | Recommended | Included / Planned | Micrometer comes with Actuator (metrics not exposed over HTTP); OpenTelemetry with the first collector |

### What each layer catches, misses and costs
Measured, not asserted: 46 seeded defects with corrected variants, plus 6 clean controls, run through the real gates by `scripts/detect_defects.py`. The deterministic gates catch 27 (Gitleaks included); 14 more fail only a test a reviewer must require (IDOR, SSRF, mass assignment, path traversal, card number in logs, money as `double`, N+1, swallowed exception, swallowed interrupt, retry storm, deadlock, timeout budget, unbounded cache, unbounded input); 5 are false negatives that pass every layer (a boxed accumulator, a regex compiled per call, two check-then-act races and a package cycle). Findings that are not the seeded defect are judged, not assumed: 6 are valid but unrelated (for example log forging in a corrected sample), 1 is a confirmed false positive (an injected `DataSource` on a clean control), 0 are unverified. Ten PMD and Error Prone rules entered the gate only after the candidate evaluation showed each catches a defect no other gate catches: [`examples/rule-candidates/CANDIDATES.md`](examples/rule-candidates/CANDIDATES.md). The full gate takes 7.4 s. Full matrix, per-gate cost and every judged finding: [`examples/defects/RESULTS.md`](examples/defects/RESULTS.md).

```sh
python3 -I scripts/detect_defects.py --jobs 4 --check        # reproduce; fails if any detection changes
python3 -I scripts/detect_defects.py --check --shard 1/2      # half of the cases (CI runs both halves in parallel)
python3 -I scripts/detect_defects.py --jobs 4 --cost 3 --write # regenerate RESULTS.md with costs
```

### Reference service
[`reference/order-service`](reference/order-service/) is a second, realistic application held to the same gate: Spring Security with ownership and tenant checks, transactions, idempotency keys, PostgreSQL with Flyway, a Kafka outbox and idempotent consumer, a transaction-aware Redis cache, a bounded async executor, HTTP timeouts and structured logs. Every Spring Boot rule it follows (proxy self-invocation, rollback rules, N+1, pagination caps, migration safety, IDOR, tenant isolation, entity exposure, validated configuration, bounded executors, graceful shutdown, timeouts, cache invalidation, idempotent consumers, connection leaks, metric cardinality) has a guard, and a seeded case proves the guard fails on the defect. Its integration tests need Docker. Projects created with `scripts/new-java-project.sh` do not include it.

### Not yet in the repository
Automatic risk-based reviewer selection, a shared JSON schema for reviewer output, `database-reviewer`, `api-reviewer` and `code-reviewer`, git pre-commit/pre-push hooks, equivalent edit hooks for Codex and Copilot, an installer with Essential/Standard/Enterprise profiles, measurements of the AI reviewer layer, the A/B/C/D experiment results (`docs/experiment.md`), PIT mutation testing and JMH benchmarks. In this monorepo, CI runs from the root `.github/workflows/`; the copies under `java-spring-boot/.github/` are the ones you take when adopting this stack as a standalone repository. GitHub branch protection (required checks and "Require review from Code Owners", which activates `.github/CODEOWNERS`), secret-scanning push protection and code scanning must be enabled in the repository settings. See "Protecting the gates" in `docs/policy.md`.

## References
- https://spotbugs.readthedocs.io/en/stable/maven.html
- https://docs.pmd-code.org/latest/pmd_rules_java_codestyle.html
- https://github.com/diffplug/spotless/tree/main/plugin-maven
- https://www.archunit.org/userguide/html/000_Index.html
- https://errorprone.info/docs/installation
- https://github.com/uber/NullAway/wiki/JSpecify-Support
- https://maven.apache.org/enforcer/enforcer-rules/
- https://github.com/gitleaks/gitleaks
- https://trivy.dev/latest/docs/target/sbom/
- https://docs.github.com/en/code-security/code-scanning
- https://docs.spring.io/spring-boot/reference/actuator/endpoints.html
- https://docs.spring.io/spring-boot/reference/testing/testcontainers.html
- https://cheatsheetseries.owasp.org/cheatsheets/Secure_Coding_with_AI_Cheat_Sheet.html
