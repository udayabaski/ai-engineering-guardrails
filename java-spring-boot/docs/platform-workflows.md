# Platform workflows

A project can take its guardrails from this repository instead of copying them. Its `ci.yml` calls
the workflows below at one pinned commit, and keeps only what belongs to the project: its code, its
policy (`guardrails.yaml`, the reviewer agents) and its reviews. A pull request in that project cannot
change the gates that judge it, and upgrading the guardrails is a reviewed change of one commit SHA.

The same files run this repository's own CI (`.github/workflows/ci.yml`), on `java-spring-boot/`. Every
pull request here therefore exercises exactly what callers use.

## The workflows

| Workflow | What it runs | Inputs |
|---|---|---|
| `quality.yml` | `./mvnw verify`: Enforcer, Error Prone and NullAway, tests, ArchUnit, Spotless, PMD, SpotBugs, the JaCoCo floor, the SBOM | `project-path`, `java-version` |
| `security.yml` | Gitleaks on the whole history; Trivy on the SBOM | `project-path`, `java-version` |
| `codeql.yml` | CodeQL (`security-extended`) | `project-path`, `java-version` |
| `review.yml` | Review evidence, Review coverage, Risk policy, Risk tier, Independent AI review ([review-orchestration.md](review-orchestration.md)) | `project-path`, `java-version`; secret `AI_REVIEW_API_KEY` (optional) |
| `report.yml` | The consolidated review report | `results` (the caller's `toJSON(needs)`) |

`project-path` is the project's directory in the calling repository: `.` for a repository that is one
project. It defaults to `java-spring-boot` (this repository's layout). `java-version` defaults to 25.

## Calling them

Pin every call to the same full commit SHA of this repository, never a branch or tag: a branch moves
under you, and a tag can be moved. Dependabot (`package-ecosystem: github-actions`) proposes the next
SHA as a pull request, which the project's own gates then judge.

```yaml
name: CI
on:
  push:
    branches: [main]
  pull_request:
permissions:
  contents: read
jobs:
  quality:
    name: Quality
    uses: OWNER/ai-engineering-guardrails/.github/workflows/quality.yml@SHA
    with:
      project-path: .
  security:
    name: Security
    uses: OWNER/ai-engineering-guardrails/.github/workflows/security.yml@SHA
    permissions:
      contents: read
      security-events: write
    with:
      project-path: .
  codeql:
    name: CodeQL
    uses: OWNER/ai-engineering-guardrails/.github/workflows/codeql.yml@SHA
    permissions:
      contents: read
      security-events: write
    with:
      project-path: .
  review:
    name: Review
    uses: OWNER/ai-engineering-guardrails/.github/workflows/review.yml@SHA
    permissions:
      contents: read
      pull-requests: write  # only the Risk tier job takes it, to label and comment
    with:
      project-path: .
    secrets:
      AI_REVIEW_API_KEY: ${{ secrets.AI_REVIEW_API_KEY }}
  report:
    name: Consolidated review report
    if: always()
    needs: [quality, security, codeql, review]
    uses: OWNER/ai-engineering-guardrails/.github/workflows/report.yml@SHA
    with:
      results: ${{ toJSON(needs) }}
  gate:
    name: Engineering Guardrails Gate  # the one required status check
    if: always()
    needs: [quality, security, codeql, review, report]
    runs-on: ubuntu-latest
    timeout-minutes: 5
    steps:
      - name: Require every guardrail
        env:
          RESULTS: ${{ toJSON(needs) }}
          EVENT: ${{ github.event_name }}
        run: |
          echo "$RESULTS" | jq -e --arg event "$EVENT" '
            to_entries | length > 0 and all(.[]; .value.result == "success"
              or (.key == "review" and $event != "pull_request" and .value.result == "skipped"))'
```

## What comes from where

| | Called from this repository | Called from another repository |
|---|---|---|
| Review harness (Review coverage, Risk policy, evidence) | the pull request's `java-spring-boot/`, which is code-owned and critical | this repository at the pinned SHA |
| Review harness and `risk-label.sh` (Risk tier, AI review) | the base commit's `java-spring-boot/` | this repository at the pinned SHA |
| Consolidated report script | the base commit | this repository at the pinned SHA |
| Policy: `guardrails.yaml`, `docs/review-result.schema.json`, `.claude/agents/` | the project (pull request or base commit, as today) | the project, the same way |
| Reviews (`.reviews/`), the tests run as evidence | the pull request | the pull request |
| `mvnw`, `tools/fetch-maven.sh`, `.trivyignore.yaml` | the project | the project |

A called workflow finds its own repository and commit in `job.workflow_repository` and
`job.workflow_sha`. Every checkout of the harness is written one way, and the configuration check
(`scripts/validate-configurations.py`) refuses any other: only when called from another repository, at
`job.workflow_sha`, and failing rather than falling back to the default branch when GitHub does not
provide the SHA. The harness is built in its own checkout and runs against the project with
`GUARDRAILS_PROJECT` (`tools/review/review.sh`).

## What the calling project needs

- A Maven project with `mvnw` and `.mvn/wrapper/`, `tools/fetch-maven.sh`, and `.trivyignore.yaml`.
- `guardrails.yaml`, `docs/review-result.schema.json` and the reviewer agents in `.claude/agents/`.
- `.github/CODEOWNERS` covering `.github/` and `guardrails.yaml`, and a ruleset requiring the
  `Engineering Guardrails Gate` check and code-owner review.

## Limits

- **The caller's `ci.yml` is still the project's.** A pull request could edit it to stop calling the
  workflows, so it is protected the way this repository protects its own: code owners on `.github/`
  and the one required check. Enforcing a workflow that pull requests cannot edit at all needs
  rulesets' "Require workflows to pass before merging", which GitHub documents for organization
  rulesets on GitHub Enterprise.
- **The pinned SHA is trusted as a whole.** Review the diff between the old and the new SHA before
  merging the update.
- **`job.workflow_repository` and `job.workflow_sha` are relied on as documented.** If GitHub leaves
  either empty, the harness checkout fails and the check with it; it never runs an unpinned harness.
