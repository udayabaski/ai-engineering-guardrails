# AI Engineering Guardrails

**An executable, measured blueprint for AI-assisted software development.** Every change, from a
person or from Claude Code, Codex or GitHub Copilot, goes through the same instructions, specialist
reviews, quality gates and CI checks, and every claim about what those checks catch is backed by a
seeded-defect experiment.

[![CI: Engineering Guardrails Gate](https://github.com/udayabaski/ai-engineering-guardrails/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/udayabaski/ai-engineering-guardrails/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
![Java 21 | 25](https://img.shields.io/badge/Java-21%20%7C%2025-orange)
![Spring Boot 4.2](https://img.shields.io/badge/Spring%20Boot-4.2-6DB33F)

| 9 | 6 | 66 + 6 | 38 | 7.4 s |
|:---:|:---:|:---:|:---:|:---:|
| reviewer agents (8 specialist, 1 general) | engineering skills | seeded defects + clean controls | policies in the registry | full local quality gate |

> **Use AI for engineering judgment. Use deterministic tools for enforcement. Use tests and measurements for evidence.**

## Quick start

```sh
git clone https://github.com/udayabaski/ai-engineering-guardrails
cd ai-engineering-guardrails/java-spring-boot
./mvnw -B clean verify      # the full quality gate on the sample application
```

Create your own project with `scripts/new-java-project.sh --group com.acme --artifact orders --profile standard`
(see [Set up a new project](#set-up-a-new-project-java--spring-boot)).

**What the measurements show** ([results](java-spring-boot/examples/defects/RESULTS.md)):
- The deterministic gates catch 27 of 46 seeded defects in the starter with no reviewer involved; tests a reviewer must ask for catch 14 more; 5 pass every layer and need a benchmark or stress test.
- In the [reference order service](java-spring-boot/reference/order-service/), every Spring Boot rule has a guard, and all 20 seeded defects are caught.
- Rules enter the gate only on evidence: ten were promoted after a candidate evaluation, and style rules that flagged 32 of 36 correct samples were left out.
- The AI layer's benefit is not shown yet: in a [pilot](java-spring-boot/examples/experiment-b/RESULTS.md) where one fully specified feature was built 9 times, plain Claude Code (Opus 5.5) passed every hidden check, as did the gated and full-framework runs, and the full framework cost about 7× as much.

| Stack | Status |
|---|---|
| [Java / Spring Boot](java-spring-boot/) | Available (Java 21 or 25, Spring Boot 4.2, Maven; [compatibility](java-spring-boot/docs/adoption.md#compatibility)) |
| Python / FastAPI | Planned |
| TypeScript / Node.js | Planned |
| Go | Planned |

## What it offers

| Layer | What you get | Role |
|---|---|---|
| 1. Engineering instructions | `AGENTS.md`, `CLAUDE.md`, Copilot instructions, `docs/policy.md` | Tell the AI how to work: constructor injection, validated inputs, no suppressed findings, never weaken a test |
| 2. Skills | Six repeatable procedures (below) | Step-by-step playbooks the AI follows for common tasks |
| 3. Specialist reviewers | Nine read-only AI reviewer agents (below) | Review risky changes and require the test that proves a fix |
| 4. Quality gates | One command: `./mvnw -B clean verify` | Block the change if any check fails |
| 5. CI enforcement | GitHub Actions, CODEOWNERS, branch protection | Block the merge; gate files need human approval |

### How it helps
- **Catches defects early and cheaply.** The local gate runs in seconds and stops common bugs before review: null dereferences, SQL injection, weak randomness, integer overflow, layering violations and exposed Actuator endpoints.
- **Points reviews at what tools can't see.** Reviewers focus on authorization, data exposure, concurrency and performance, and close each finding with a test, not a comment.
- **Stops the AI from "fixing" checks instead of code.** Edits to gate configuration (build file, rules, CI, coverage floor) trigger a permission prompt and need code-owner review.
- **Works the same across assistants.** Claude Code, Codex and Copilot get the same instructions, skills and reviewers.
- **Is backed by evidence.** 66 seeded defects (each with a corrected variant) and 6 clean controls are run through the real gates, and every finding is judged: true positive, valid but unrelated, confirmed false positive or unverified. The results show what each layer catches and misses, and what it costs: [RESULTS.md](java-spring-boot/examples/defects/RESULTS.md).

## Status: what is operational and what is planned

This is a reference blueprint. Each control below is in one of three states. **Operational** means it runs and blocks a change today. **Provided, not validated** means the files ship, but nothing in this repository checks that the assistant follows them. **Planned** means it does not exist yet.

| Control | State | Evidence |
|---|---|---|
| Quality gate: Error Prone, NullAway, PMD, SpotBugs + FindSecBugs, ArchUnit, JUnit + JaCoCo, Spotless, Enforcer, CycloneDX SBOM | Operational | `./mvnw -B clean verify` fails on any finding; runs in CI on every PR |
| Secret scanning (Gitleaks), vulnerable dependencies (Trivy), data-flow security (CodeQL) | Operational (CI only) | `security.yml` and `codeql.yml` on every PR, push to `main` and on a schedule |
| Seeded-defect measurement: 66 paired cases (46 starter, 20 order service) and 6 clean controls; every finding classified as target, valid-unrelated, confirmed false positive or unverified | Operational | Starter: deterministic gates catch 27 of 46, reviewer-required tests 14 more, 5 false negatives; 6 valid-unrelated findings, 1 confirmed false positive, 0 unverified: [RESULTS.md](java-spring-boot/examples/defects/RESULTS.md). `detect_defects.py --check` runs in CI and fails when results drift or a tool fails to run |
| Project generator | Operational | [`scripts/new-java-project.sh`](scripts/new-java-project.sh); generated projects pass the gate |
| Gate-file protection: Claude Code hook + CODEOWNERS | Operational | Edits to gate files trigger a prompt; CODEOWNERS needs a branch rule to take effect |
| Required checks and code-owner review on `main` | Repository setting | Rulesets ship in `.github/rulesets/`; apply them once per repository with `gh api` (see [policy](java-spring-boot/docs/policy.md#protecting-the-gates)) |
| Candidate-rule evaluation: a rule enters the gate only if it catches a seeded defect with no false positives | Operational | [CANDIDATES.md](java-spring-boot/examples/rule-candidates/CANDIDATES.md): of PMD quickstart (~200 rules), 20 targeted rules and every Error Prone warning, 10 were promoted |
| Instructions, 9 reviewer agents, 6 skills for Claude Code, Codex and Copilot | Provided, not validated | Definitions ship for all three assistants; whether each one loads and follows them is not tested |
| Edit hooks for Codex and Copilot | Planned | Only Claude Code has hooks |
| AI reviewer effectiveness (recall, test yield, false positives, token cost) | Planned | Protocol defined in [measurement-protocol.md](shared-engineering-policies/measurement-protocol.md), not yet run |
| End-to-end A/B/C/D experiment | Pilot run (A, C, D; one task) | 9 runs with Claude Code and Opus 5.5: every run passed all hidden checks, so no measurable difference on that task; the full framework cost about 7× as much. A ceiling, not a verdict: [RESULTS.md](java-spring-boot/examples/experiment-b/RESULTS.md). Condition B, other tasks and other models not run |
| Reference order service: Spring Security (ownership, tenants), transactions, idempotency, PostgreSQL + Flyway, Kafka outbox and idempotent consumer, Redis cache, bounded async, timeouts, observability | Operational | [`reference/order-service`](java-spring-boot/reference/order-service/): a guard test or static rule for each Spring Boot rule, proven by 20 seeded cases; integration tests on real containers (Testcontainers) |
| Risk-based review orchestration: diff classifier selects reviewers; reviewers return a common JSON schema; each review is bound to the exact diff; CI gate requires them | Operational (version 1) | [review-orchestration.md](java-spring-boot/docs/review-orchestration.md); required check `Review coverage`. Reviewers' output is relayed by the coding agent; running reviewers in CI is the next step |
| Independent AI review in CI: the reviewers the plan requires run against a model with no tools, from the base commit's reviewers and policy; the pipeline binds each review to the diff. Any vendor: Anthropic, OpenAI or compatible, Gemini, or a command. A consolidated report joins every check, the tier, the AI review and the route | Built, advisory mode; not yet run with a key | [review-orchestration.md](java-spring-boot/docs/review-orchestration.md#independent-ai-review); `Independent AI review` and `Consolidated review report` jobs inside the required gate. Add the `AI_REVIEW_API_KEY` secret to run it |
| Routing evaluation: every seeded defect opened as a pull request through the risk classifier, with a hash-based tune/held-out split | Measured | Owning reviewer required: before 15 of 66; after new rules designed on the tune half, tune 21% to 67%, **held-out 24% to 36%**, for 76 reviews instead of 51 (528 to review everything). Behaviour defects (mass assignment, N+1, races) are not routed by path or pattern, so every production change also gets the general `code-reviewer`: any AI reviewer 59% to 100%, owning specialist unchanged, 142 reviews: [ROUTING.md](java-spring-boot/examples/defects/ROUTING.md), [routing-evaluation.md](java-spring-boot/docs/routing-evaluation.md). Checked in `./mvnw verify` |
| AI reviewer recall: the owning reviewer reviews each seeded defect and its fix, through the CI's independent review, with any provider | Built, not yet run | Needs a key: `review.sh recall` estimates first (114 reviews, about 690k input tokens), `--run` sends them: [reviewer-recall.md](java-spring-boot/docs/reviewer-recall.md) |
| Agent capacity controller: review demand (rho, weighted by risk tier), CI queue time and change failure rate set a pressure; bands with hysteresis decide whether agents may start new work | Built, advisory | [capacity-controller.md](java-spring-boot/docs/capacity-controller.md); `Agent capacity` workflow (hourly, read-only), `tools/review/capacity-status.sh` for agents. Admission is an instruction plus an exit code, not yet enforced |
| Risk tiers and routing: five tiers (very low to critical); only documentation is very low, unknown changes get a human, gate changes are critical, a model can raise a tier but never lower it; each tier's route (approvals of the head commit, a maintainer, a design proposal) is checked against the pull request | Operational, advisory mode | [review-orchestration.md](java-spring-boot/docs/review-orchestration.md#risk-tiers); `Risk policy` job inside the required gate; a `risk:<tier>` label and comment on each pull request. Advisory here (a sole maintainer cannot approve their own PRs); `policy_mode: enforce` blocks. Auto-merge, team approvers and merge queue are next |
| Guardrail registry (`guardrails.yaml`): stack, quality floor, protected paths, agents and skills, 38 policies mapped to their tools, tests, reviewers and seeded cases | Operational (version 1: drift check) | `GuardrailsRegistryTest` fails the build when assistants' agents or skills diverge, protected paths differ between the registry, hook, shell guard and CODEOWNERS, the coverage floor drifts, or a policy names a rule that is missing, excluded or did not catch its case. Generating per-assistant configuration from it is planned |
| AI agent security: OS sandbox with a network allowlist, credential isolation, command and MCP policy, read-only reviewers, audit log, approval boundaries | Operational for Claude Code and Codex (configuration schema-validated and tested); Copilot via repository settings | [agent-security.md](java-spring-boot/docs/agent-security.md); `AgentSecurityPolicyTest` fails if the policy is weakened. The sandbox's runtime behavior depends on client and OS: check once per platform |
| Vulnerability policy: every HIGH/CRITICAL reported (fixed and unfixed), fixable ones block, unfixed ones need a time-boxed decision | Operational | Trivy report and SARIF in code scanning; risk acceptances expire in `.trivyignore.yaml` |
| Static-analysis exclusion registry: every exclusion and suppression approved by a human, with scope, justification and regression tests | Operational | [`static-analysis-exclusions.md`](java-spring-boot/docs/static-analysis-exclusions.md); `SuppressionRegistryTest` fails on an unregistered suppression |
| Performance validation, levels 1–3: static rules, JMH microbenchmarks (time, bytes/op, GC), JFR and async-profiler procedures | Operational | [`benchmarks/`](java-spring-boot/benchmarks/) with 7 scenarios and measured [results](java-spring-boot/benchmarks/results/RESULTS.md); [performance framework](java-spring-boot/docs/performance.md) |
| Performance validation, level 4: load tests (Gatling or k6) against the order service: N+1 vs batch fetching, payload size, pool sizing | Planned | Scenarios defined in [docs/performance.md](java-spring-boot/docs/performance.md) |
| Adoption profiles (essential, standard, enterprise), tested on Java 21 and 25 with Spring Boot 4.2; Spring Boot 3.5 not supported | Operational | `new-java-project.sh --profile --java`; CI generates and verifies every profile on both Java versions ([adoption](java-spring-boot/docs/adoption.md)) |
| Baseline mode for existing codebases: today's findings become tracked debt, only new findings fail, debt can only shrink | Operational | `tools/baseline/create.sh` (`--prune`), `BaselineDebtTest` ratchet |
| Mutation testing (PIT), enterprise profile | Operational | `./mvnw verify -Pmutation`, floor 70%; found two boundary gaps behind 100% line coverage |
| Python / FastAPI, TypeScript / Node.js, Go | Planned | Folders and a candidate tool mapping only |

## Agents (reviewers)

Read-only: they can read and search code but cannot edit it. Each finding includes severity, file and line, a failure scenario, a fix, and the test or measurement that verifies it.

| Agent | Reviews |
|---|---|
| `security-reviewer` | Injection, authentication, object-level authorization (IDOR), tenant isolation, secrets, sensitive data in logs, Actuator exposure |
| `performance-reviewer` | Boxing, allocations, N+1 queries, pagination, blocking I/O, pool sizing; proposes JMH or load tests |
| `reliability-reviewer` | Concurrency, races, transactions, retries, idempotency, timeouts, bounded queues |
| `spring-reviewer` | Spring Boot usage: bean scopes and singleton state, `@Transactional`/`@Async` proxy boundaries, configuration validation, error handling |
| `architecture-reviewer` | Layering, dependency direction, cohesion, package boundaries |
| `test-reviewer` | Missing negative, boundary and integration tests; tests that cannot fail |
| `operations-reviewer` | Health probes, metrics, safe logging, graceful shutdown, configuration |
| `dependency-reviewer` | New dependencies, versions, licenses, build and supply-chain integrity |
| `code-reviewer` | General correctness on every production change: logic and boundaries, error handling, input validation, sensitive data; specialist topics when that specialist is not on the change |

## Skills

| Skill | Use it to |
|---|---|
| `implement-feature` | Build a feature end to end: plan, implement, test, run the gate, request the relevant reviewers |
| `quality-gate` | Run `./mvnw -B clean verify`, read the reports, and fix root causes instead of scanners |
| `security-audit` | Review a security-sensitive change and plan negative tests (such as cross-user access) |
| `performance-audit` | Review performance risks and design a measurement (JMH, query count, load test) |
| `database-change` | Make and verify a persistence or schema change safely |
| `production-readiness` | Check a change before release: operations, rollback, observability |

## Hooks (Claude Code)

| Hook | When | What it does |
|---|---|---|
| `protect-gates.sh` | Before the AI edits a file | Edits to quality gates, reviewer agents, skills and instructions become a permission prompt with a reason |
| `format-java.sh` | After the AI edits a Java file | Formats the file with Spotless immediately |
| `guard-bash.sh` | Before the AI runs a shell command | Denies credential reads and `curl … \| sh`; asks before gate edits through the shell, skipped gates, git-hook changes or environment dumps |
| `audit-log.sh` | After every tool call | Appends the tool and target, secrets redacted, to `.claude/audit/actions.jsonl` |

## Quality-gate plugins and tools

| Tool | Catches |
|---|---|
| Error Prone + NullAway | Compile-time bug patterns and null-safety errors, plus four checks raised to errors by measurement: `BigDecimal.equals`, missing enum cases, modifying a collection while iterating, unclosed `Files.lines` streams |
| SpotBugs + FindSecBugs | Bytecode-level bugs and security patterns (SQL injection, weak random) |
| PMD | 9 measured rules: empty catch, unnecessary boxing, complexity, lost exception causes, eager logging, naming |
| ArchUnit | Architecture rules: layers, constructor injection, no `System.out` |
| JUnit 5 + JaCoCo | Behavior tests and a coverage floor (80% line, 70% branch) |
| Spotless (Google Java Format) | Formatting |
| Maven Enforcer | Java/Maven versions, pinned plugins, dependency convergence |
| CycloneDX | Software bill of materials (SBOM) |
| Gitleaks, Trivy, CodeQL *(CI)* | Hardcoded secrets, vulnerable dependencies (all HIGH/CRITICAL reported; fixable ones block), data-flow security issues |
| Dependabot *(GitHub)* | Weekly dependency and Actions updates |

## Where each piece lives

| Assistant | Instructions | Agents | Skills |
|---|---|---|---|
| Claude Code | `CLAUDE.md` | `.claude/agents/` | `.claude/skills/` (+ hooks in `.claude/settings.json`) |
| Codex | `AGENTS.md` | `.codex/agents/` | `.agents/skills/` |
| GitHub Copilot | `.github/copilot-instructions.md` | `.github/agents/` | `.github/skills/` |

## Set up a new project (Java / Spring Boot)

**Prerequisites**

| Tool | Needed for | Notes |
|---|---|---|
| JDK 21 or 25 | Building and testing | 25 is the default; Maven is not needed (`./mvnw` downloads a pinned, checksum-verified version) |
| Git | Everything | The generator copies the template from the last commit |
| Perl | `scripts/new-java-project.sh` | Preinstalled on macOS and most Linux |
| jq | Claude Code hooks (gate protection, Bash guard, audit log) | `brew install jq` / `apt install jq`; without it the hooks cannot decide and the policy tests skip |
| Python 3 | Seeded-defect harness, `validate-configurations.py`, baseline mode | Standard library only |
| Docker (or Colima) | The reference order service's integration tests | Not needed for generated projects |

### With the script (recommended)
```sh
git clone https://github.com/udayabaski/ai-engineering-guardrails.git
cd ai-engineering-guardrails
scripts/new-java-project.sh --group com.acme --artifact order-service \
  --owner @acme/platform-leads --verify
```

This creates `../order-service`, a standalone project with every guardrail in place, and runs its quality gate. The script:

1. Copies the `java-spring-boot` blueprint from the last commit (`git archive`), so uncommitted or untracked files never leak into a new project.
2. Removes what only this framework repository needs: `examples/` (the seeded-defect cases and candidate-rule evaluation), `scripts/` (the harness that runs them), `reference/` (the reference order service) and `benchmarks/` (the JMH benchmarks; copy the module to add your own). Your project keeps every gate, test, agent, skill, hook and CI workflow, and does not run the seeded-defect experiment.
3. Renames the Java package (`com.acme.orderservice` by default) and the Maven `groupId` and `artifactId`.
4. Sets `spring.application.name` and the code owners in `.github/CODEOWNERS`.
5. Writes a project `README.md`, and keeps the full guardrail reference as `docs/guardrails.md`.
6. Runs `git init`, and with `--verify` runs `./mvnw -B clean verify`.

| Option | Meaning | Default |
|---|---|---|
| `--group` | Maven groupId, e.g. `com.acme` | required |
| `--artifact` | Maven artifactId and project name, e.g. `order-service` | required |
| `--package` | Java base package | `<group>.<artifact without dashes>` |
| `--owner` | CODEOWNERS owner, e.g. `@acme/platform-leads` | `@your-org/your-team` placeholder |
| `--dir` | Where to create the project | `../<artifact>` |
| `--profile` | `essential` (new and small projects), `standard` (production services) or `enterprise` (critical systems: + mutation testing, review orchestration); see [adoption](java-spring-boot/docs/adoption.md) | `standard` |
| `--java` | `21` or `25`; both tested with Spring Boot 4.2 | `25` |
| `--verify` | Run the quality gate when done | off |
| `--no-git` | Skip `git init` | off |

### Then
1. **Replace the sample endpoint** (`api/PriceController`, `service/PriceService`) with your own code. Keep at least one controller and one service, so the architecture rules and the coverage gate have code to check.
2. **Push to a new GitHub repository, and in its settings:**
   - Protect `main` with the rulesets the project ships in `.github/rulesets/` (one required check, the Engineering Guardrails Gate; pull requests; code-owner review):
     `for f in .github/rulesets/*.json; do gh api -X POST repos/OWNER/REPO/rulesets --input "$f"; done`
     (first time only; to change an existing ruleset, update it with PUT: [policy](java-spring-boot/docs/policy.md#protecting-the-gates))
   - Turn on secret scanning with push protection, and code scanning.
3. **Start your assistant inside the project folder** so it loads the instructions, agents, skills and hooks. Then ask it to use the skills, for example "use implement-feature to add an endpoint that cancels an order".

<details>
<summary>Manual setup, without the script</summary>

```sh
cp -R ai-engineering-guardrails/java-spring-boot order-service
cd order-service
rm -rf examples scripts reference benchmarks docs/experiment.md
git init
```
- `pom.xml`: change `groupId`, `artifactId` and `version`.
- Rename the `example.guardrails` package in `src/main/java` and `src/test/java`, and update `@AnalyzeClasses(packages = …)` in `ArchitectureTest.java`.
- `src/main/resources/application.properties`: set `spring.application.name`.
- `.github/CODEOWNERS` and `.claude/hooks/protect-gates.sh`: replace the owner with your team, delete the `scripts/`, `examples/` and `reference/` entries, and update the `ArchitectureTest` path.
- Run `./mvnw spotless:apply` and then `./mvnw -B clean verify`.
</details>

Adding guardrails to an **existing** project instead? See [Adopt in an existing project](java-spring-boot/README.md#adopt-in-an-existing-project).

## Repository layout
```
ai-engineering-guardrails/
├── LICENSE, CONTRIBUTING.md, SECURITY.md, CHANGELOG.md
├── scripts/
│   ├── new-java-project.sh            create a project from the Java template (--profile, --java)
│   └── validate-configurations.py     repository-wide consistency (CI: Configuration consistency)
├── shared-engineering-policies/       stack-neutral rules for every stack
│   ├── layer-model.md, defect-taxonomy.md, measurement-protocol.md
│   └── schemas/                       guardrails.schema.json, review-result.schema.json (canonical)
├── java-spring-boot/                  the self-contained Java template
│   ├── AGENTS.md, CLAUDE.md, .claude/, .codex/, .agents/, .github/   instructions, agents, skills, hooks, CI
│   ├── guardrails.yaml                the stack's registry (validated against the shared schema)
│   ├── config/, src/, docs/           gates, sample app, policies
│   ├── tools/                         review orchestration and baseline mode (ship with the template)
│   ├── examples/                      seeded defects, clean controls, candidate rules (framework only)
│   ├── scripts/                       the seeded-defect harness (framework only)
│   ├── benchmarks/                    JMH benchmarks and measured results (framework only)
│   └── reference/order-service/       advanced reference service (framework only)
├── python-fastapi/                    planned
├── typescript-nodejs/                 planned
└── go/                                planned
```

**Why this shape.** Each stack template is self-contained: a project generated from it needs nothing
from the rest of this repository, so everything a project runs (gates, agents, skills, hooks, review
orchestration, baseline mode) lives inside the stack. What only proves the framework (seeded
defects, the harness, benchmarks, the reference service) is dropped by the generator. Stack-neutral
contracts (the taxonomy and the schemas) are canonical in `shared-engineering-policies/`; each stack
keeps identical copies, and tests fail when they drift. Deliberately not split out yet: per-profile
directories (profiles are marked blocks the generator removes, so there is one copy of every file),
a root orchestration package and generated per-assistant adapters (worth extracting once a second
stack needs them), and a root `experiments/` folder (the harness is stack-specific until results are
compared across stacks).

## Learn more
- [Java stack details](java-spring-boot/README.md): full toolset, tool ownership, adoption tiers
- [Engineering policy](java-spring-boot/docs/policy.md): protected paths, merge policy, finding exceptions
- [Layer model](shared-engineering-policies/layer-model.md) and [defect taxonomy](shared-engineering-policies/defect-taxonomy.md)
- [Detection results](java-spring-boot/examples/defects/RESULTS.md) and [how they are measured](shared-engineering-policies/measurement-protocol.md)
