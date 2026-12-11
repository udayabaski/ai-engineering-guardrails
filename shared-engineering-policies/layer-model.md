# Layer model

> Use AI for engineering judgment. Use deterministic tools for enforcement. Use tests and measurements for evidence.

Every stack implements the same five layers. The tools differ; the authority of each layer does not.

| # | Layer | What it is | Authority | Can it block a merge? |
|---|---|---|---|---|
| 1 | Engineering instructions | `AGENTS.md`, `CLAUDE.md`, Copilot instructions, the stack's policy | Guidance the agent reads | No |
| 2 | Skills | Repeatable procedures (implement a feature, run the quality gate, security audit) | Procedure | No |
| 3 | Specialist reviewers | Read-only AI reviewers (security, performance, reliability, architecture, test, operations, dependency, and a general code reviewer for every production change) | Advisory. A finding counts only with evidence or a test | Only through the test they require |
| 4 | Deterministic gates | One local command (`./mvnw verify`, `pytest` + linters, `npm test` + linters, `go test` + vet) | Enforcement | Yes |
| 5 | CI/CD enforcement | Required workflows, branch protection, code-owner review of gate files | Enforcement | Yes |

## Rules that hold in every stack
1. **Cheap deterministic gates run first.** The coding agent fixes their failures before any reviewer runs. Reviewers spend tokens only on code that already passes.
2. **A reviewer's output is a test, not an opinion.** Reviewer findings are not gates. A reviewer closes a finding by naming the test or measurement that would fail. That test then becomes part of layer 4. The measurements in each stack show that this is the largest single source of caught defects (see [measurement-protocol.md](measurement-protocol.md)).
3. **Agents may not change the definition of success.** Gate configuration, coverage floors, suppression files, seeded-defect expectations and the harness need human approval (hook prompt, CODEOWNERS and branch protection).
4. **Each concern has exactly one gating owner.** Two tools gating the same concern double the false positives and the suppression work and catch nothing new. A tool is added only when the measurements show defects it uniquely catches.
5. **Missing evidence is a failure.** An AI review that is missing, malformed or incomplete is not a pass. A test that was not run is reported as not run.

## Tool mapping

Java is implemented and measured. The other columns are **candidates** until that stack has its own seeded-defect results; replace them with what the measurements justify.

| Concern | Java / Spring Boot (measured) | Python / FastAPI (candidate) | TypeScript / Node.js (candidate) | Go (candidate) |
|---|---|---|---|---|
| Formatting | Spotless + Google Java Format | ruff format | Prettier | gofmt |
| Compile-time bugs / types | Error Prone | mypy or pyright (strict) | tsc `--strict` | go vet |
| Null safety | NullAway + JSpecify | mypy/pyright `Optional` checking | `strictNullChecks` | nilaway |
| Source smells | PMD (focused ruleset) | ruff | ESLint (typescript-eslint) | staticcheck |
| Bytecode / deeper bug patterns | SpotBugs | – | – | staticcheck |
| Security patterns | FindSecBugs | bandit (via ruff `S` rules) | eslint-plugin-security | gosec |
| Data-flow security | CodeQL | CodeQL | CodeQL | CodeQL |
| Architecture rules | ArchUnit | import-linter | dependency-cruiser | go-arch-lint or depguard |
| Tests / coverage | JUnit 5 + JaCoCo | pytest + coverage.py | Vitest or Jest + c8 | go test `-cover` |
| Concurrency | (reviewer + stress test) | (reviewer + stress test) | (reviewer) | `go test -race` |
| Secrets | Gitleaks | Gitleaks | Gitleaks | Gitleaks |
| SBOM / vulnerable deps | CycloneDX + Trivy | CycloneDX + Trivy (or pip-audit) | CycloneDX + Trivy (or npm audit) | CycloneDX + Trivy (or govulncheck) |
| Benchmarks | JMH | pytest-benchmark | tinybench / mitata | `testing.B` |
