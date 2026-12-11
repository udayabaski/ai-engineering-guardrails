# Adoption

How to adopt these guardrails: which Java and Spring Boot versions are tested, how much to turn on
(profiles), and how to bring an existing codebase in without first fixing every historical finding
(baseline mode).

## Compatibility

Tested configurations: CI generates a project with each adoption profile and runs its full gate on
each row (`Compatibility` jobs in `.github/workflows/java-spring-boot.yml`).

| Java | Spring Boot | Intended audience | Status |
|---|---|---|---|
| 21 | 4.2 | Enterprise applications on the previous LTS Java | Tested |
| 25 | 4.2 | New projects on the latest LTS Java | Tested (default) |
| 21 | 3.5 | Existing applications not yet on Spring Boot 4 | Not supported |

Create a Java 21 project with `scripts/new-java-project.sh ... --java 21`. The reference order service
and the JMH benchmarks use Java 25 only.

**Why not Spring Boot 3.5.** It is more than a version change: Spring Boot 4 moves to Jackson 3
(`tools.jackson` instead of `com.fasterxml.jackson`), relocates auto-configuration classes into
per-technology modules, and renames starters and test slices (`spring-boot-starter-webmvc`,
`spring-boot-webmvc-test`). Supporting 3.5 means a second, separately tested variant. For a 3.5
application, the instructions, agents, skills, hooks, PMD and SpotBugs configuration, CI workflows
and baseline mode carry over unchanged; the tests that use Jackson 3 and the Boot 4 test modules do
not. Upgrading to Spring Boot 4 is the supported path.

## Profiles

Choose with `scripts/new-java-project.sh ... --profile essential|standard|enterprise`
(default `standard`). Each profile includes the one before it.

| Profile | For | Adds | Required checks |
|---|---|---|---|
| **Essential** | New and small projects | Spotless, SpotBugs with FindSecBugs, PMD, JUnit with the JaCoCo coverage floor, CycloneDX SBOM, Maven Enforcer, Gitleaks; instructions, skills, hooks, agent-security settings, suppression registry | Quality gates, Secrets |
| **Standard** | Production services | Error Prone, NullAway, ArchUnit, the eight read-only reviewer agents, the guardrail registry and its drift check, Trivy, CodeQL | + Vulnerable dependencies, CodeQL |
| **Enterprise** | Critical systems | Mutation testing (PIT, `./mvnw verify -Pmutation`, floor 70%), risk-based review orchestration (required reviews bound to the exact diff) | + Review coverage |

Supply-chain controls (pinned actions, checksum-verified tools, the Maven wrapper checksum, SBOM,
Dependabot) and the static-analysis exclusion registry are in every profile: they cost nothing at
build time. Performance budgets are not automated yet ([performance.md](performance.md), level 4 is
planned).

Mutation testing earned its place: on the starter it found two surviving boundary mutants
(`< 0` changed to `<= 0`) behind 100% line coverage. Nothing tested that a zero price or quantity is
accepted.

## Baseline mode: adopting in an existing codebase

Turning every gate on in an existing application typically yields hundreds of findings. Baseline
mode records today's findings as tracked debt, so the gate fails only on **new** findings while the
old ones are paid down.

```sh
tools/baseline/create.sh          # record SpotBugs and PMD findings and today's coverage in config/baseline/
./mvnw -B clean verify            # passes; any new finding fails
tools/baseline/create.sh --prune  # after fixing debt: drop entries that no longer occur (never adds)
```

| Gate | Baseline mechanism |
|---|---|
| SpotBugs | `config/baseline/spotbugs-baseline.xml` (`excludeBugsFile`): known bugs matched by type, class and method, so they survive edits elsewhere in a file |
| PMD | `config/baseline/pmd-baseline.properties` (`excludeFromFailureFile`): known class and rule pairs |
| Coverage | The floor is set to today's level (never above 80% line, 70% branch) in `pom.xml` and `guardrails.yaml`; raise it as tests are added, never lower it |
| NullAway | Built in: only `@NullMarked` packages are checked, so mark packages as they are cleaned |
| ArchUnit | Use ArchUnit's `FreezingArchRule.freeze(rule)`: existing violations are stored, new ones fail |
| Error Prone | No baseline: its ERROR-level checks are bugs, and existing code usually has few. Fix them, or register a narrow exclusion ([static-analysis-exclusions.md](static-analysis-exclusions.md)) |

The baseline profile in `pom.xml` turns on by itself when `config/baseline/` exists.
`BaselineDebtTest` is the ratchet: the counts in `config/baseline/debt.json` must match the baseline
files, so debt cannot be added quietly and a reduction must be recorded. `config/` is protected:
changes to a baseline need code-owner review.

This was tested end to end on a simulated legacy project. With legacy violations the gate failed.
After `create.sh` it passed. A new violation failed. Fixing a legacy finding and pruning lowered the
debt (from 4 SpotBugs and 2 PMD entries to 3 and 1). A line slipped into the baseline file failed
the ratchet.

## Existing project without the generator

1. Merge the POM plugins, `.mvn/jvm.config` (needed by Error Prone), `.mvn/maven.config` (longer
   retries when Maven Central rate-limits), the PMD ruleset and the SpotBugs filter into your build; keep your parent and dependency management.
2. Copy the contract (`AGENTS.md`, `CLAUDE.md`), `docs/`, the assistant directories and hooks you
   want for your profile, `tools/baseline/` and the tests in `src/test/java/.../` that guard the
   configuration (`SuppressionRegistryTest`, `AgentSecurityPolicyTest`, `BaselineDebtTest`).
3. Run `tools/baseline/create.sh`, commit `config/baseline/`, and require the CI checks on the
   protected branch (`.github/rulesets/`).
